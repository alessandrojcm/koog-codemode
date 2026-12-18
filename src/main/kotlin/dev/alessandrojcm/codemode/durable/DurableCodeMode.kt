package dev.alessandrojcm.codemode.durable

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.entity.AIAgentStorageKey
import ai.koog.agents.core.agent.entity.createStorageKey
import ai.koog.agents.core.feature.AIAgentGraphFeature
import ai.koog.agents.core.feature.config.FeatureConfig
import ai.koog.agents.core.feature.pipeline.AIAgentGraphPipeline
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.FeatureOrder
import dev.alessandrojcm.codemode.ProgramFailureException
import dev.alessandrojcm.codemode.ProgramResult
import dev.alessandrojcm.codemode.identifyCodeModeCalls
import dev.alessandrojcm.codemode.names
import dev.alessandrojcm.codemode.outcomeOf
import dev.alessandrojcm.codemode.supervision.Attempt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.WeakHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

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
 * Install it after `Persistence`, and after every other feature, such as event handlers and OpenTelemetry, so that
 * they see a failed code-mode call: see the failures below. [installDurableCodeMode] installs both in that order, and
 * must then be the last install call. Both rules are checked:
 * - Installing it without `Persistence` installed before it throws [DurableCodeModeSetupException].
 * - When the agent run starts, before its first node, the run fails with [DurableCodeModeSetupException], which names
 *   the features installed after this one. Koog's debugger, which Koog installs itself, is allowed after it. Koog
 *   doesn't publish the install order, so this check reads it from Koog's pipeline by reflection; on a Koog release
 *   that stores it differently, the check logs a warning and is skipped.
 *
 * With it installed, every call of a [CodeModeTool], whatever its name and whichever node runs it, is a durable program
 * run in [journal]:
 * - Its **run id** is [DurableRuns.runId]`(agent run id, tool-call id)`. The agent run id is Koog's session id
 *   (`agent.run(input, sessionId)`), and `Persistence` restores the LLM response holding the tool call, so a later
 *   agent run of the same session finds the same run id and replays the program's journal. Each code-mode call gets a
 *   run id, and a journal, of its own, since tool-call ids are unique within a session.
 * - Its wiring is checked first. The agent run fails with [DurableCodeModeSetupException], which the supervisors
 *   don't retry, if a code-mode call has no tool-call id (its run id would not be stable), or if its tool-call id is
 *   used by another call of the session's prompt (a provider that reuses ids would get the other call's recorded
 *   result, or a [ProgramMismatchException]). The last check sees only the calls the prompt still holds: after
 *   history compression has dropped a call, its id may come back unnoticed. `Persistence`, without which a later
 *   attempt would ask the LLM again, get new tool-call ids, and recover nothing, is checked at install.
 * - Its **epoch** is the [Attempt.epoch] in the agent run's coroutine context, which a
 *   [Supervisor][dev.alessandrojcm.codemode.supervision.Supervisor] puts there; without one, or when it is `null`, each
 *   execution takes the run's next epoch.
 * - With [snapshots], it saves a snapshot about every [snapshotEvery] delivered results and a recovery resumes from the
 *   latest one, replaying only the journal records after it (see Snapshots below).
 * - Its program's calls are tied to the code-mode call in Koog's events, spans and metadata, as
 *   [CodeModeTracing][dev.alessandrojcm.codemode.CodeModeTracing] ties them; installing both does no harm.
 * - Its program hash covers the code-mode tool's [inputs][dev.alessandrojcm.codemode.ProgramInput], and its journal's
 *   header names the code-mode tool.
 * - Other tool calls run as before.
 *
 * Failures that make a durable program run unsafe to continue ([FencedOutException], [ProgramMismatchException],
 * [ReplayDivergedException], [DurableCodeModeSetupException], the journal store's own errors, and exceptions from the
 * agent's environment) fail the agent run with that exception, and the LLM never reads it. Koog's environment reports
 * the code-mode call as failed to the features installed before this one (all of them, as this one is installed
 * last), then this feature throws the failure, which
 * fails the node before `Persistence` can checkpoint it; a node running calls in parallel cancels the others. A tool's
 * own failure is still a result the program receives.
 *
 * Without this feature code-mode tools behave exactly as before, and programs are not durable.
 *
 * ## Replay
 *
 * Each tool result is appended to the run's journal before the program receives it. Running the same program under the
 * same run id again replays the journal: a call whose call key is journaled gets its recorded result without the tool
 * running, in the recorded delivery order; the first call with no record, and every call after it, runs live and is
 * appended. A run that finished returns its recorded output without running at all, even when its epoch is too low to
 * claim it: a finished journal takes no more writes, so there is no owner to fence. Call keys are
 * `<runId>:<generation>:<callIndex>`, with the [generation][JournalHeader.generation] of the run's journal.
 * `Math.random`, `crypto` and `Date.now` come from the journal's header, so they give the same values on replay;
 * `Date.now` never advances during a run.
 *
 * The run fails, instead of handing the program an error, when the journal cannot be written ([FencedOutException]
 * or the store's own failure), when the run id's journal belongs to another program ([ProgramMismatchException]), or
 * when the replay diverges from the journal ([ReplayDivergedException]): a replayed call differs from its record, or
 * the replay stalls, waiting for a result whose call the program never makes. A call that was running when a run died
 * runs again on replay: tools read the call key with
 * [CodeModeTool.callKeyOf][dev.alessandrojcm.codemode.CodeModeTool.callKeyOf] and must dedupe on it to apply an effect
 * only once.
 *
 * ## Snapshots
 *
 * With [snapshots], a run also saves a [snapshot][ProgramSnapshot] of its VM each time [snapshotEvery] more results
 * have been delivered, and a recovery resumes from the latest one instead of replaying the whole journal (ADR 0003).
 * Snapshots only save time; the journal stays the source of truth:
 * - The count is not exact. Once [snapshotEvery] more results have been delivered, the run is stopped at its next
 *   step boundary, and results delivered meanwhile are in the snapshot too. A stop psychoscript refuses skips that
 *   snapshot, and the run asks again [snapshotEvery] results later.
 * - A snapshot is saved only after every result it covers is journaled, and in the background: the run doesn't wait
 *   for [SnapshotStore.put]. Taking one stops the run at its next step boundary and resumes it in place, which costs
 *   about a fifth of a millisecond for a small program and grows with its state: about half a millisecond for 75 KB.
 * - A recovery uses the latest snapshot only if it was written by this library's psychoscript build, the journal holds
 *   every result it covers, and its bytes are intact and belong to this run and program. It then replays only the
 *   records after it. Otherwise it replays the whole journal, with the same result.
 * - The run's snapshots are deleted once it finishes.
 * - A failed [SnapshotStore.put], [SnapshotStore.latest] or [SnapshotStore.delete] is logged and the run carries on.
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

        /**
         * How many results a program run delivers before it asks for the next snapshot; must be positive. A snapshot
         * may cover more (see [DurableCodeMode]).
         */
        public var snapshotEvery: Int = DEFAULT_SNAPSHOT_EVERY

        internal val listeners = mutableListOf<ProgramRunListener>()

        /**
         * Calls [listener] with a [ProgramRunReport] each time a durable program run's execution ends, in the order
         * registered. Replayed calls emit no Koog tool events, so this is how a recovered run is observed; for
         * OpenTelemetry, see `ProgramRunSpanAdapter` in the `koog-codemode-opentelemetry` module.
         */
        public fun onProgramRun(listener: ProgramRunListener) {
            listeners += listener
        }
    }

    /** The failures of program runs that must stop the agent run, until [Feature]'s interceptor rethrows them. */
    private val stopping: MutableSet<Throwable> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    /**
     * Runs [run], the program of code-mode tool [toolName]'s call [toolCallId], as a durable program run under
     * [DurableRuns.runId] of [context]'s run id and the tool-call id, once the wiring is checked. A failure other than
     * the program's own ([ProgramFailureException]) is noted, so that [Feature]'s interceptor fails the agent run with
     * it once Koog's environment has reported the call as failed.
     */
    internal suspend fun runDurably(
        context: AIAgentContext,
        toolCallId: String?,
        toolName: String,
        run: suspend () -> ProgramResult,
    ): ProgramResult {
        val outcome =
            outcomeOf {
                val runId = runId(context, toolCallId, toolName)
                val epoch = currentCoroutineContext()[Attempt]?.epoch
                val durable = DurableProgramRun(journal, runId, epoch, snapshots, snapshotEvery)
                withContext(durable + ProgramRunReporter(listeners)) { run() }
            }
        val failure = outcome.exceptionOrNull()
        if (failure is Exception && failure !is ProgramFailureException && failure !is CancellationException) {
            stopping += failure
        }
        return outcome.getOrThrow()
    }

    /**
     * The run id of code-mode tool [toolName]'s call [toolCallId], once the wiring is checked: see [DurableCodeMode].
     */
    private suspend fun runId(
        context: AIAgentContext,
        toolCallId: String?,
        toolName: String,
    ): String {
        val id =
            toolCallId ?: throw DurableCodeModeSetupException(
                "Durable code mode needs tool-call ids: the LLM gave a $toolName call none, so its program run would " +
                    "have no stable run id",
            )
        requireUniqueId(context, id, toolName)
        return DurableRuns.runId(context.runId, id)
    }

    /** Fails if [id] is the id of another tool call of the session's prompt too. */
    private suspend fun requireUniqueId(
        context: AIAgentContext,
        id: String,
        toolName: String,
    ) {
        val calledInPrompt =
            context.llm.readSession {
                prompt.messages
                    .filterIsInstance<Message.Assistant>()
                    .flatMap { message -> message.parts.filterIsInstance<MessagePart.Tool.Call>() }
                    .count { it.id == id }
            }
        if (calledInPrompt > 1) {
            throw DurableCodeModeSetupException(
                "Durable code mode needs tool-call ids unique within a session: the $toolName call '$id' has an id " +
                    "another tool call of the session has, so its program run would be taken for that call's. Use a " +
                    "provider, or a mock LLM, that gives each tool call an id of its own",
            )
        }
    }

    /** Installs [DurableCodeMode] into a graph agent. */
    public companion object Feature : AIAgentGraphFeature<Config, DurableCodeMode> {
        /**
         * [Config.snapshotEvery]'s default. A snapshot of a small program costs about as much as replaying a dozen
         * results from an in-memory journal, so this keeps snapshots under a tenth of a run's cost while a recovery
         * replays at most this many results.
         */
        public const val DEFAULT_SNAPSHOT_EVERY: Int = 32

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
            // Koog installs a feature in the pipeline once its install returns: this sees only the features before it.
            if (pipeline.feature(Persistence::class, Persistence) == null) {
                throw DurableCodeModeSetupException(
                    "DurableCodeMode needs Koog's Persistence installed before it, with storage every agent instance " +
                        "of the session shares: without it, a later attempt asks the LLM again, gets new tool-call " +
                        "ids, and replays none of the program runs' journals. Install both, in that order, with " +
                        "installDurableCodeMode(storage)",
                )
            }
            val durable = DurableCodeMode(journal, config.snapshots, config.snapshotEvery, config.listeners.toList())
            // A code-mode tool finds its call's id here, for its run id, and links its program's calls to the call, as
            // CodeModeTracing does.
            identifyCodeModeCalls(this, pipeline)
            pipeline.interceptAgentStarting(this) { requireInstalledLast(pipeline) }
            // Koog's environment turns a tool's exception into a result for the LLM; this stops the agent run instead.
            pipeline.interceptToolCallFailed(this) { event ->
                val error = event.error
                if (error != null && durable.stopping.remove(error)) throw error
            }
            return durable
        }

        /**
         * Fails if a feature was installed after [DurableCodeMode]: it would not see `onToolCallFailed` for a
         * code-mode call that stops the agent run, since this feature's interceptor throws before it.
         */
        private fun requireInstalledLast(pipeline: AIAgentGraphPipeline) {
            val after = FeatureOrder.of(pipeline)?.installedAfter(this).orEmpty()
            if (after.isNotEmpty()) {
                throw DurableCodeModeSetupException(
                    "DurableCodeMode must be installed after every other feature, but it was installed before " +
                        "${names(after)}: a code-mode call that stops the agent run is reported as failed only to " +
                        "the features installed before DurableCodeMode. Install DurableCodeMode, or " +
                        "installDurableCodeMode(storage), last",
                )
            }
        }
    }
}

/**
 * Where a [CodeModeTool] reports how each execution of its durable program run ended: [DurableCodeMode]'s listeners.
 */
internal class ProgramRunReporter(
    private val listeners: List<ProgramRunListener>,
) : AbstractCoroutineContextElement(ProgramRunReporter) {
    fun ended(report: ProgramRunReport) {
        listeners.forEach { it.onProgramRun(report) }
    }

    companion object Key : CoroutineContext.Key<ProgramRunReporter>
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
