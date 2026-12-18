package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.MockExecutorDSLBuilder
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.serialization.typeToken
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.durable.CallResult
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.DurableCodeModeSetupException
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.InMemorySnapshotStore
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalRecord
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.durable.ProgramRunSpanAdapter
import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SNAPSHOT_BUILD
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.durable.programHash
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import dev.alessandrojcm.codemode.testing.mockLLMPrograms
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

private const val SESSION = "session-1"
private const val CALL_ID = "call-1"
private const val RUN_ID = "$SESSION:$CALL_ID"
private const val QUESTION = "Spell the word"
private const val ANSWER = "The word is abcd"

/** Four calls, one after another, so a crash at the third leaves the first two journaled. */
private val PROGRAM =
    """
    const a = await tools.step({ name: "a" })
    const b = await tools.step({ name: "b" })
    const c = await tools.step({ name: "c" })
    const d = await tools.step({ name: "d" })
    return a + b + c + d
    """.trimIndent()

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** Kills the agent run, as a node dying would: Koog's environment turns an `Exception` into a tool failure. */
private class NodeCrash : Error("simulated node crash")

/**
 * One tool, `step`, that returns the name it is given. It records the names it was called with, crashes the node the
 * first time it is called with a name in [crashOnce] (once [beforeCrash] returns), and waits for a name's gate when one
 * is set.
 */
private class Letters(
    crashOnce: Set<String> = emptySet(),
    gated: Set<String> = emptySet(),
    private val beforeCrash: suspend () -> Unit = {},
) : ToolBase<Letters.Args, String>(typeToken<Args>(), typeToken<String>(), "step", "Returns its name.") {
    @Serializable
    data class Args(
        val name: String,
    )

    private val crashes = ConcurrentHashMap.newKeySet<String>().apply { addAll(crashOnce) }
    val gates = ConcurrentHashMap(gated.associateWith { CompletableDeferred<Unit>() })
    val started = MutableStateFlow(emptyList<String>())
    val calls: List<String> get() = started.value
    val origins = ConcurrentLinkedQueue<ProgramCall?>()

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        started.update { it + args.name }
        origins += CodeModeTool.programCallOf(metadata)
        if (crashes.remove(args.name)) {
            beforeCrash()
            throw NodeCrash()
        }
        gates[args.name]?.await()
        return args.name
    }
}

/** An [InMemorySnapshotStore] that notes the most delivered results of a snapshot it has stored. */
private class NotingSnapshotStore(
    private val delegate: SnapshotStore = InMemorySnapshotStore(),
) : SnapshotStore by delegate {
    val stored = MutableStateFlow(0L)

    override suspend fun put(snapshot: ProgramSnapshot) {
        delegate.put(snapshot)
        stored.update { maxOf(it, snapshot.delivered) }
    }
}

/**
 * What every attempt of a session shares, as separate nodes would: the tools' effects, the LLM, the journal store and
 * the checkpoints. Each [agent] is a fresh agent instance, with `Persistence` and [DurableCodeMode] installed.
 */
private class Session(
    val letters: Letters = Letters(),
    val journal: JournalStore = InMemoryJournalStore(),
    private val snapshots: SnapshotStore? = null,
    private val idCalls: Boolean = false,
    private val persistence: Boolean = true,
    toolCalls: MockExecutorDSLBuilder.() -> Unit = {
        mockLLMProgram(PROGRAM, CALL_ID) onRequestEquals QUESTION
    },
) {
    val codeMode = CodeModeTool(listOf(letters))
    val checkpoints = InMemoryPersistenceStorageProvider()
    val llmCalls = AtomicInteger()
    val reports = ConcurrentLinkedQueue<ProgramRunReport>()
    private val executor =
        getMockExecutor {
            toolCalls()
            mockLLMAnswer(ANSWER) onRequestContains "\"abcd\""
            mockLLMAnswer("done").asDefaultResponse
        }

    fun agent(
        listener: ProgramRunListener? = null,
        installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    ): GraphAIAgent<String, String> =
        AIAgent(
            promptExecutor = executor,
            agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
            strategy = strategy(),
            toolRegistry =
                ToolRegistry {
                    tool(letters)
                    tool(codeMode)
                },
            installFeatures = {
                if (persistence) install(Persistence) { storage = checkpoints }
                install(DurableCodeMode) {
                    journal = this@Session.journal
                    snapshots = this@Session.snapshots
                    snapshotEvery = 1
                    onProgramRun { reports += it }
                    listener?.let(::onProgramRun)
                }
                handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } }
                installFeatures()
            },
        )

    suspend fun run(
        listener: ProgramRunListener? = null,
        installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    ): String = agent(listener, installFeatures).use { it.run(QUESTION, SESSION) }

    /** Runs the session under a [LocalSupervisor] in [scope], each attempt with a fresh agent. */
    suspend fun supervise(scope: CoroutineScope): String =
        LocalSupervisor(scope = scope).run(
            SupervisedAgent("speller", String.serializer(), String.serializer()) { input, sessionId ->
                agent().use { it.run(input, sessionId) }
            },
            SESSION,
            QUESTION,
        )

    private fun strategy() =
        strategy<String, String>("durable-code-mode") {
            val solve by subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
                val callLLM by nodeLLMRequest()
                val executeTools by nodeExecuteTools(parallel = true)
                val sendToolResults by nodeLLMSendToolResults()
                edge(nodeStart forwardTo callLLM)
                edge(
                    callLLM forwardTo executeTools onToolCalls { true } transformed { calls ->
                        // Koog's mock gives the calls of a multi-call response no ids; a real LLM does.
                        if (idCalls) {
                            ToolCalls(
                                calls.toolCalls.mapIndexed {
                                    i,
                                    call,
                                    ->
                                    call.copy(id = "call-$i")
                                },
                            )
                        } else {
                            calls
                        }
                    },
                )
                edge(callLLM forwardTo nodeFinish onTextMessage { true })
                edge(executeTools forwardTo sendToolResults)
                edge(sendToolResults forwardTo executeTools onToolCalls { true })
                edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
            }
            edge(nodeStart forwardTo solve)
            edge(solve forwardTo nodeFinish)
        }
}

class DurableCodeModeAgentTest {
    @Test
    fun `a supervised session that crashed mid-program resumes from Persistence and replays its journal`() =
        runTest(timeout = 30.seconds) {
            val session = Session(Letters(crashOnce = setOf("c")))
            val supervisor = LocalSupervisor(scope = backgroundScope)
            val speller =
                SupervisedAgent("speller", String.serializer(), String.serializer()) { input, sessionId ->
                    session.agent().use { it.run(input, sessionId) }
                }

            val answer = supervisor.run(speller, SESSION, QUESTION)

            assertEquals(ANSWER, answer)
            assertEquals(2, session.llmCalls.get(), "attempt 2 took the program from its checkpoint, not the LLM")
            // Attempt 1 ran a and b, then crashed in c; attempt 2 replayed a and b, and ran c and d.
            assertEquals(listOf("a", "b", "c", "c", "d"), session.letters.calls)
            val journal = checkNotNull(session.journal.read(RUN_ID))
            assertEquals(2, journal.epoch, "attempt 2 owns the run")
            assertEquals("""{"type":"success","value":"abcd"}""", journal.output)
            assertEquals(listOf("a", "b", "c", "d").map { """{"name":"$it"}""" }, journal.records.map { it.argsJson })
            val (crashed, resumed) = session.reports.toList()
            assertIs<NodeCrash>(crashed.failure)
            // c was running when the node crashed: it ran, but only attempt 2 journaled it.
            assertEquals(ProgramRunReport(RUN_ID, 1, null, 0, 2, false, crashed.failure, unjournaledCalls = 1), crashed)
            assertEquals(ProgramRunReport(RUN_ID, 2, null, 2, 2, false, null), resumed)
        }

    @Test
    fun `a LocalSupervisor in a new process resumes a session an earlier process left half-done`() =
        runTest(timeout = 30.seconds) {
            val session = Session(Letters(crashOnce = setOf("c")))
            val speller =
                SupervisedAgent("speller", String.serializer(), String.serializer()) { input, sessionId ->
                    session.agent().use { it.run(input, sessionId) }
                }
            // The first process's only attempt dies in c, after journaling a and b.
            val firstProcess = LocalSupervisor(maxAttempts = 1, scope = backgroundScope)
            val _ = assertFailsWith<SupervisedSessionFailedException> { firstProcess.run(speller, SESSION, QUESTION) }

            // A new process: a fresh supervisor, numbering its attempts from 1 again, and fresh agents. Only the
            // journal store and Persistence's storage are shared with the first.
            val answer = LocalSupervisor(scope = backgroundScope).run(speller, SESSION, QUESTION)

            assertEquals(ANSWER, answer)
            assertEquals(2, session.llmCalls.get(), "the new process took the program from its checkpoint, not the LLM")
            assertEquals(listOf("a", "b", "c", "c", "d"), session.letters.calls)
            val journal = checkNotNull(session.journal.read(RUN_ID))
            assertEquals(2, journal.epoch, "attempt 1 of the new process took the journal's next epoch")
            assertEquals("""{"type":"success","value":"abcd"}""", journal.output)
            assertEquals(ProgramRunReport(RUN_ID, 2, null, 2, 2, false, null), session.reports.last())
        }

    @Test
    fun `with a snapshot store, a crashed session resumes its program from the latest snapshot`() =
        runTest(timeout = 30.seconds) {
            val snapshots = NotingSnapshotStore()
            // Snapshots are stored in the background, so the node only dies once the one after b is stored.
            val letters = Letters(crashOnce = setOf("c"), beforeCrash = { snapshots.stored.first { it >= 2 } })
            val session = Session(letters, snapshots = snapshots)
            val speller =
                SupervisedAgent("speller", String.serializer(), String.serializer()) { input, sessionId ->
                    session.agent().use { it.run(input, sessionId) }
                }

            val answer = LocalSupervisor(scope = backgroundScope).run(speller, SESSION, QUESTION)

            assertEquals(ANSWER, answer)
            // Attempt 1 snapshotted after a and after b, then crashed in c. Attempt 2 resumed after b, so it made no
            // call for a or b: c, in flight at the snapshot, ran again live, then d.
            assertEquals(listOf("a", "b", "c", "c", "d"), session.letters.calls)
            assertEquals(ProgramRunReport(RUN_ID, 2, 2, 0, 2, false, null), session.reports.last())
            assertNull(snapshots.latest(RUN_ID, SNAPSHOT_BUILD), "a finished run's snapshots are deleted")
        }

    @Test
    fun `a durable program's calls know their code-mode call and run, with or without CodeModeTracing as well`() =
        runTest(timeout = 30.seconds) {
            val session = Session()

            val answer = session.run { install(CodeModeTracing) }

            assertEquals(ANSWER, answer)
            val generation = checkNotNull(session.journal.read(RUN_ID)).header.generation
            assertEquals(
                (0L..3L).map { ProgramCall(CodeModeTool.DEFAULT_NAME, CALL_ID, RUN_ID, "$RUN_ID:$generation:$it", it) },
                session.letters.origins.toList(),
            )
            assertEquals(
                CodeModeTool.DEFAULT_NAME,
                session.journal
                    .read(RUN_ID)
                    ?.header
                    ?.codeModeTool,
            )
        }

    @Test
    fun `the supervisor's attempt reaches the node as the program run's epoch`() =
        runTest(timeout = 30.seconds) {
            val session = Session()

            val answer = withContext(Attempt(SESSION, 7, epoch = 7)) { session.run() }

            assertEquals(ANSWER, answer)
            assertEquals(7, session.journal.read(RUN_ID)?.epoch)
            assertEquals(listOf(7L), session.reports.map { it.epoch })
        }

    @Test
    fun `two run_code calls in one LLM response get their own run ids and journals`() =
        runTest(timeout = 30.seconds) {
            val session =
                Session(idCalls = true) {
                    mockLLMPrograms(
                        listOf(
                            """return await tools.step({ name: "x" })""",
                            """return await tools.step({ name: "y" })""",
                        ),
                    ) onRequestEquals QUESTION
                }

            val _ = session.run()

            val x = checkNotNull(session.journal.read("$SESSION:call-0"))
            val y = checkNotNull(session.journal.read("$SESSION:call-1"))
            assertEquals("""{"type":"success","value":"x"}""", x.output)
            assertEquals(listOf("""{"name":"x"}"""), x.records.map { it.argsJson })
            assertEquals("""{"type":"success","value":"y"}""", y.output)
            assertEquals(listOf("""{"name":"y"}"""), y.records.map { it.argsJson })
            assertEquals(setOf("$SESSION:call-0", "$SESSION:call-1"), session.reports.map { it.runId }.toSet())
        }

    @Test
    fun `a run_code call without a tool-call id fails the session at once, without retries`() =
        runTest(timeout = 30.seconds) {
            val session =
                Session {
                    mockLLMProgram(PROGRAM) onRequestEquals QUESTION
                }

            val failure = assertFailsWith<SupervisedSessionFailedException> { session.supervise(backgroundScope) }

            assertEquals(1, failure.attempts, "a missing id is not worth retrying")
            val cause = assertIs<DurableCodeModeSetupException>(failure.cause)
            assertEquals(true, cause.message?.contains("tool-call ids"), cause.message)
            assertEquals(emptyList(), session.letters.calls)
        }

    @Test
    fun `durable code mode without Persistence fails the session at once, without retries`() =
        runTest(timeout = 30.seconds) {
            val session = Session(persistence = false)

            val failure = assertFailsWith<SupervisedSessionFailedException> { session.supervise(backgroundScope) }

            assertEquals(1, failure.attempts)
            val cause = assertIs<DurableCodeModeSetupException>(failure.cause)
            assertEquals(true, cause.message?.contains("Persistence"), cause.message)
            assertEquals(emptyList(), session.letters.calls)
            assertEquals(emptyList(), session.journal.listRunIds(""))
        }

    @Test
    fun `a tool-call id reused by a later LLM response fails the agent run instead of replaying the first run`() =
        runTest(timeout = 30.seconds) {
            val session =
                Session {
                    mockLLMProgram(PROGRAM, CALL_ID) onRequestEquals QUESTION
                    // A provider that numbers tool calls per response gives the next one the same id.
                    // The mock gives a tool call an id only for an exact match: the first program's result.
                    mockLLMProgram(PROGRAM, CALL_ID) onRequestEquals "\"abcd\""
                }

            val failure = assertFailsWith<DurableCodeModeSetupException> { session.run() }

            assertEquals(true, failure.message?.contains("'$CALL_ID'"), failure.message)
            assertEquals(listOf("a", "b", "c", "d"), session.letters.calls)
            assertEquals(listOf(RUN_ID), session.journal.listRunIds(""))
        }

    @Test
    fun `durable code mode without a journal store fails to install`() =
        runTest(timeout = 30.seconds) {
            val session = Session()

            val failure =
                assertFailsWith<IllegalArgumentException> {
                    AIAgent(
                        promptExecutor = getMockExecutor { mockLLMAnswer("done").asDefaultResponse },
                        agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
                        strategy = strategy<String, String>("empty") { edge(nodeStart forwardTo nodeFinish) },
                        toolRegistry = ToolRegistry { tool(session.codeMode) },
                        installFeatures = {
                            install(Persistence) { storage = session.checkpoints }
                            install(DurableCodeMode) {}
                        },
                    ).use { it.run(QUESTION, SESSION) }
                }

            assertEquals(true, failure.message?.contains("journal"), failure.message)
        }

    @Test
    fun `a program run fenced out by a later attempt fails the agent run without telling the LLM`() =
        runTest(timeout = 30.seconds) {
            val session = Session(Letters(gated = setOf("a")))
            val stale =
                launch {
                    val _ = assertFailsWith<FencedOutException> { session.run() }
                }
            // A later attempt takes the run over while a is running.
            val _ = session.letters.started.first { "a" in it }
            val takeover = session.journal.claim(checkNotNull(session.journal.read(RUN_ID)).header, epoch = null)
            val _ =
                session.letters.gates
                    .getValue("a")
                    .complete(Unit)
            stale.join()

            assertEquals(2, takeover.epoch)
            assertEquals(1, session.llmCalls.get(), "the failure never went back to the LLM")
            assertEquals(emptyList(), checkNotNull(session.journal.read(RUN_ID)).records)
            assertNull(session.journal.read(RUN_ID)?.output)
            assertIs<FencedOutException>(session.reports.single().failure)
        }

    @Test
    fun `a recovered run's replay shows on its run_code span`() =
        runTest(timeout = 30.seconds) {
            val session = Session()
            // An earlier attempt journaled a and b.
            val header = JournalHeader(RUN_ID, programHash(PROGRAM, listOf(session.letters.descriptor)), 1, 0)
            val epoch = session.journal.claim(header, epoch = null).epoch
            listOf("a", "b").forEachIndexed { i, name ->
                val record =
                    JournalRecord(
                        i.toLong(),
                        i.toLong(),
                        "step",
                        """{"name":"$name"}""",
                        CallResult.Success("\"$name\""),
                    )
                session.journal.recordCall(RUN_ID, epoch, record)
            }
            val exporter = CollectingSpanExporter()
            val programRuns = ProgramRunSpanAdapter()

            val answer =
                withContext(Attempt(SESSION, 2, epoch = 2)) {
                    session.run(programRuns) {
                        install(OpenTelemetry) {
                            addSpanExporter(exporter)
                            addSpanAdapter(programRuns)
                            setShutdownOnAgentClose(true)
                        }
                    }
                }

            assertEquals(ANSWER, answer)
            assertEquals(listOf("c", "d"), session.letters.calls)
            val span =
                exporter
                    .awaitSpans { spans -> spans.any { it.name == TOOL_SPAN_PREFIX + CodeModeTool.DEFAULT_NAME } }
                    .single { it.name == TOOL_SPAN_PREFIX + CodeModeTool.DEFAULT_NAME }
            // Koog's OpenTelemetry bridge exports every attribute value as a string.
            val attributes =
                span.attributes
                    .asMap()
                    .entries
                    .associate { it.key.key to it.value.toString() }
            assertEquals(RUN_ID, attributes[ProgramRunSpanAdapter.RUN_ID])
            assertEquals("2", attributes[ProgramRunSpanAdapter.EPOCH])
            assertEquals("2", attributes[ProgramRunSpanAdapter.REPLAYED_CALLS])
            assertEquals("2", attributes[ProgramRunSpanAdapter.LIVE_CALLS])
            assertEquals("false", attributes[ProgramRunSpanAdapter.RECORDED_OUTPUT])
        }
}
