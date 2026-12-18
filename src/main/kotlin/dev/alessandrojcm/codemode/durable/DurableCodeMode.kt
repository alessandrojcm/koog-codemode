package dev.alessandrojcm.codemode.durable

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.context.feature
import ai.koog.agents.core.agent.entity.AIAgentStorageKey
import ai.koog.agents.core.agent.entity.createStorageKey
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.feature.AIAgentGraphFeature
import ai.koog.agents.core.feature.config.FeatureConfig
import ai.koog.agents.core.feature.pipeline.AIAgentGraphPipeline
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.prompt.message.Message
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
 *     journal = JdbcJournalStore(dataSource) // required: shared by every agent that may recover the session
 *     snapshots = JdbcSnapshotStore(dataSource) // optional: recover from a snapshot instead of replaying everything
 * }
 * ```
 *
 * With it installed, [nodeExecuteToolsInCodeMode][dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode] runs every
 * [CodeModeTool.NAME] call as a durable program run ([DurableProgramRun]) in [journal]:
 * - Its **run id** is [DurableRuns.runId]`(agent run id, run_code tool-call id)`. The agent run id is Koog's session
 *   id (`agent.run(input, sessionId)`), and `Persistence` restores the LLM response holding the tool call, so a later
 *   agent run of the same session finds the same run id and replays the program's journal. Each `run_code` call gets a
 *   run id, and a journal, of its own.
 * - Its wiring is checked first. The agent run fails with [DurableCodeModeSetupException], which the supervisors
 *   don't retry, if Koog's `Persistence` is not installed (a later attempt would ask the LLM again, get new tool-call
 *   ids, and recover nothing), if a `run_code` call has no tool-call id (its run id would not be stable), or if its
 *   tool-call id is used by another call of the session's prompt (a provider that reuses ids would get the other
 *   call's recorded result, or a [ProgramMismatchException]). The last check sees only the calls the prompt still
 *   holds: after history compression has dropped a call, its id may come back unnoticed.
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
 * [Config.journal] has no default, so that each agent instance can't quietly get a store of its own: a supervisor's
 * next attempt is usually a new agent instance, which recovers nothing from a journal it can't see. Give every
 * instance the same stores, such as one [InMemoryJournalStore] for the process.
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
        /**
         * Where program runs keep their journals; shared by every agent instance that may recover the same sessions.
         * Required: installing [DurableCodeMode] without it throws [IllegalArgumentException].
         */
        public var journal: JournalStore? = null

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
     * parallel and through [context]'s environment, with each [CodeModeTool.NAME] call durable under
     * [DurableRuns.runId] of [context]'s run id and its tool-call id. Returns the results in the order of [calls], or
     * throws the first failure that must stop the agent run, once the calls still running are cancelled. Throws
     * [DurableCodeModeSetupException] before running anything if the wiring can't recover the program runs.
     */
    internal suspend fun executeTools(
        context: AIAgentContext,
        calls: List<MessagePart.Tool.Call>,
    ): List<ReceivedToolResult> {
        val environment = context.environment
        val runIds = runIds(context, calls)
        val epoch = currentCoroutineContext()[Attempt]?.epoch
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

    /**
     * The run id of each of [calls] that is a [CodeModeTool.NAME] call, `null` for the others, once the wiring is
     * checked: see [DurableCodeMode].
     */
    private suspend fun runIds(
        context: AIAgentContext,
        calls: List<MessagePart.Tool.Call>,
    ): List<String?> {
        val programs = calls.filter { it.tool == CodeModeTool.NAME }
        if (programs.isEmpty()) return calls.map { null }
        requirePersistence(context)
        val ids =
            programs.map { call ->
                call.id ?: throw DurableCodeModeSetupException(
                    "Durable code mode needs tool-call ids: the LLM gave a ${CodeModeTool.NAME} call none, so its " +
                        "program run would have no stable run id",
                )
            }
        requireUniqueIds(context, ids)
        return calls.map { call ->
            call.id?.takeIf { call.tool == CodeModeTool.NAME }?.let { DurableRuns.runId(context.runId, it) }
        }
    }

    private fun requirePersistence(context: AIAgentContext) {
        if (context.feature(Persistence) == null) {
            throw DurableCodeModeSetupException(
                "Durable code mode needs Koog's Persistence installed, with storage every agent instance of the " +
                    "session shares: without it, a later attempt asks the LLM again, gets new tool-call ids, and " +
                    "replays none of the program runs' journals",
            )
        }
    }

    /** Fails if one of [ids] is given twice, or to another tool call of the session's prompt. */
    private suspend fun requireUniqueIds(
        context: AIAgentContext,
        ids: List<String>,
    ) {
        val calledInPrompt =
            context.llm.readSession {
                prompt.messages
                    .filterIsInstance<Message.Assistant>()
                    .flatMap { message -> message.parts.filterIsInstance<MessagePart.Tool.Call>() }
                    .mapNotNull { it.id }
            }
        val counts = calledInPrompt.groupingBy { it }.eachCount()
        val reused = ids.firstOrNull { id -> ids.count { it == id } > 1 || counts.getOrElse(id) { 0 } > 1 }
        if (reused != null) {
            throw DurableCodeModeSetupException(
                "Durable code mode needs tool-call ids unique within a session: the ${CodeModeTool.NAME} call " +
                    "'$reused' has an id another tool call of the session has, so its program run would be taken " +
                    "for that call's. Use a provider, or a mock LLM, that gives each tool call an id of its own",
            )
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
            val journal =
                requireNotNull(config.journal) {
                    "DurableCodeMode needs a journal store, shared by every agent instance that may recover the same " +
                        "sessions: a supervisor's next attempt is usually a new agent instance, and recovers nothing " +
                        "from a store it can't see. Set journal, for example to one InMemoryJournalStore for the process"
                }
            return DurableCodeMode(journal, config.snapshots, config.snapshotEvery, config.listeners.toList())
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
            unjournaledCalls = run?.unjournaledCount ?: 0,
        )
    }
}
