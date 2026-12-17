package dev.alessandrojcm.codemode.durable

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.AIAgentStorageKey
import ai.koog.agents.core.agent.entity.createStorageKey
import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.feature.AIAgentGraphFeature
import ai.koog.agents.core.feature.config.FeatureConfig
import ai.koog.agents.core.feature.pipeline.AIAgentGraphPipeline
import ai.koog.prompt.message.MessagePart
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.supervision.Attempt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The Koog feature that makes code mode durable. Installed next to Koog's `Persistence`, it lets an agent run that died
 * in the middle of a program run resume it instead of repeating its tool calls:
 *
 * ```kotlin
 * install(Persistence) { storage = … }
 * install(DurableCodeMode) {
 *     journal = JdbcJournalStore(dataSource) // default: InMemoryJournalStore()
 *     snapshots = JdbcSnapshotStore(dataSource) // optional: recover from a snapshot instead of replaying everything
 * }
 * ```
 *
 * With it installed, [nodeExecuteToolsInCodeMode][dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode] runs every
 * [CodeModeTool.NAME] call as a durable program run ([DurableProgramRun]) in [journal]:
 * - Its **run id** is `<agent run id>:<run_code tool-call id>`. The agent run id is Koog's session id
 *   (`agent.run(input, sessionId)`), and `Persistence` restores the LLM response holding the tool call, so a later
 *   agent run of the same session finds the same run id and replays the program's journal. Each `run_code` call in
 *   one LLM response gets a run id, and a journal, of its own. A `run_code` call without a tool-call id fails the agent
 *   run with [IllegalStateException], since its run id would not be stable.
 * - Its **epoch** is the [Attempt.epoch] in the agent run's coroutine context, which a
 *   [Supervisor][dev.alessandrojcm.codemode.supervision.Supervisor] puts there; without one, or when it is `null`, each
 *   execution takes the run's next epoch.
 * - With [snapshots], it saves a snapshot every [snapshotEvery] delivered results and a recovery resumes from the
 *   latest one, replaying only the journal records after it (see [DurableProgramRun]).
 * - Other tool calls in the same node run as before, in parallel with the program runs.
 *
 * Failures that make a durable program run unsafe to continue ([FencedOutException], [ProgramMismatchException],
 * [ReplayDivergedException], the journal store's own errors, and exceptions from the agent's environment) fail the
 * agent run with that exception: the node cancels its other calls and throws, and the LLM never reads it. A tool's own
 * failure is still a result the program receives. Koog's tool events still see the `run_code` call fail.
 *
 * Without this feature the node behaves exactly as before, and programs are not durable.
 *
 * The default [InMemoryJournalStore] lives as long as the agent it was installed in. To recover a run in a new agent
 * instance, as a supervisor's next attempt usually is, give every instance the same stores.
 */
public class DurableCodeMode private constructor(
    /** Where this agent's program runs keep their journals. */
    public val journal: JournalStore,
    /** Where this agent's program runs keep their snapshots; `null` if they take none. */
    public val snapshots: SnapshotStore?,
    /** How many results a program run delivers between two snapshots. */
    public val snapshotEvery: Int,
    private val listeners: List<ProgramRunListener>,
) {
    /** [DurableCodeMode]'s configuration. */
    public class Config : FeatureConfig() {
        /** Where program runs keep their journals; shared by every agent that may recover the same sessions. */
        public var journal: JournalStore = InMemoryJournalStore()

        /**
         * Where program runs keep their snapshots (ADR 0003), shared like [journal]; `null`, the default, takes none,
         * and a recovery replays the whole journal. Snapshots only save time: the journal stays the source of truth.
         */
        public var snapshots: SnapshotStore? = null

        /** How many results a program run delivers between two snapshots; must be positive. */
        public var snapshotEvery: Int = DurableProgramRun.DEFAULT_SNAPSHOT_EVERY

        internal val listeners = mutableListOf<ProgramRunListener>()

        /**
         * Calls [listener] with a [ProgramRunReport] each time a durable program run's execution ends, in the order
         * registered. Replayed calls emit no Koog tool events, so this is how a recovered run is observed; see
         * [ProgramRunSpanAdapter] for OpenTelemetry.
         */
        public fun onProgramRun(listener: ProgramRunListener) {
            listeners += listener
        }
    }

    /**
     * Runs [calls] as [nodeExecuteToolsInCodeMode][dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode] does, in
     * parallel and through [environment], with each [CodeModeTool.NAME] call durable under
     * `<agentRunId>:<tool-call id>`. Returns the results in the order of [calls], or throws the first failure that must
     * stop the agent run, once the calls still running are cancelled.
     */
    internal suspend fun executeTools(
        environment: AIAgentEnvironment,
        agentRunId: String,
        calls: List<MessagePart.Tool.Call>,
    ): List<ReceivedToolResult> {
        val epoch = currentCoroutineContext()[Attempt]?.epoch
        val runIds =
            calls.map { call ->
                if (call.tool != CodeModeTool.NAME) {
                    null
                } else {
                    val callId =
                        checkNotNull(call.id) {
                            "Durable code mode needs tool-call ids: the LLM gave a ${CodeModeTool.NAME} call " +
                                "none, so its program run would have no stable run id"
                        }
                    "$agentRunId:$callId"
                }
            }
        val node = DurableNode(listeners)
        return coroutineScope {
            // A failure that must stop the agent run ends the node at once, cancelling the calls still running.
            val stopOnFailure = launch { throw node.failure.await() }
            val results =
                withContext(node) {
                    supervisorScope {
                        calls
                            .zip(runIds) { call, runId ->
                                val durable =
                                    runId?.let { DurableProgramRun(journal, it, epoch, snapshots, snapshotEvery) }
                                async(durable ?: EmptyCoroutineContext) { environment.executeTool(call) }
                            }.awaitAll()
                    }
                }
            stopOnFailure.cancel()
            // The failure may have come with the last result, before stopOnFailure ran.
            if (node.failure.isCompleted) throw node.failure.await()
            results
        }
    }

    /** Installs [DurableCodeMode] into a graph agent. */
    public companion object Feature : AIAgentGraphFeature<Config, DurableCodeMode> {
        override val key: AIAgentStorageKey<DurableCodeMode> = createStorageKey("koog-codemode-durable")

        override fun createInitialConfig(agentConfig: AIAgentConfig): Config = Config()

        override fun install(
            config: Config,
            pipeline: AIAgentGraphPipeline,
        ): DurableCodeMode {
            require(config.snapshotEvery > 0) { "snapshotEvery must be positive, was ${config.snapshotEvery}" }
            return DurableCodeMode(config.journal, config.snapshots, config.snapshotEvery, config.listeners.toList())
        }
    }
}

/**
 * A [DurableCodeMode] node running its calls: where the [CodeModeTool] it runs reports a program run's [failure] that
 * must stop the agent run, and its [ProgramRunReport]s. The node, not the tool, throws the failure, because Koog's
 * environment turns a tool's exception into a result for the LLM.
 */
internal class DurableNode(
    private val listeners: List<ProgramRunListener>,
) : AbstractCoroutineContextElement(DurableNode) {
    val failure = CompletableDeferred<Throwable>()

    /** Reports how a program run's execution ended; [report]'s failure, if any, then stops the node. */
    fun ended(report: ProgramRunReport) {
        listeners.forEach { it.onProgramRun(report) }
        report.failure?.let { val _ = failure.complete(it) }
    }

    companion object Key : CoroutineContext.Key<DurableNode>
}

/** What a durable program run's execution has done so far, for its [ProgramRunReport]. */
internal class ProgramRunTally(
    private val runId: String,
) {
    @Volatile
    var run: JournaledRun? = null

    @Volatile
    var finishedEpoch: Long? = null

    fun report(failure: Throwable?): ProgramRunReport {
        val run = run
        return ProgramRunReport(
            runId = runId,
            epoch = run?.epoch ?: finishedEpoch,
            resumedFromSnapshot = run?.resumedFromSnapshot,
            replayedCalls = run?.replayedCount ?: 0,
            liveCalls = run?.liveCount ?: 0,
            returnedRecordedOutput = finishedEpoch != null,
            failure = failure,
        )
    }
}
