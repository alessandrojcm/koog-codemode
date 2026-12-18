package dev.alessandrojcm.codemode.opentelemetry

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.serialization.typeToken
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeStrategy
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private const val SESSION = "session-1"
private const val CALL_ID = "call-1"
private const val QUESTION = "Spell the word"
private const val ANSWER = "The word is abcd"

/** Koog names a tool call's span `execute_tool <tool name>`, per the GenAI semantic conventions. */
private const val RUN_CODE_SPAN = "execute_tool ${CodeModeTool.DEFAULT_NAME}"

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

/** One tool, `step`, that returns the name it is given, and crashes the node the first time it is given `c`. */
private class Letters :
    ToolBase<Letters.Args, String>(typeToken<Args>(), typeToken<String>(), "step", "Returns its name.") {
    @Serializable
    data class Args(
        val name: String,
    )

    private val crashed = AtomicBoolean()
    val calls = ConcurrentLinkedQueue<String>()

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        calls += args.name
        if (args.name == "c" && crashed.compareAndSet(false, true)) throw NodeCrash()
        return args.name
    }
}

/** Keeps the attributes of every `run_code` span as it ends, on the thread that ends it. */
@OptIn(ExperimentalApi::class)
private class RunCodeSpans : SpanProcessor {
    private val ended = MutableStateFlow(emptyList<Map<String, String>>())

    /** The attributes of the `run_code` spans that have ended, with their values as strings. */
    val attributes: List<Map<String, String>> get() = ended.value

    override fun onEnd(span: ReadableSpan) {
        if (span.name == RUN_CODE_SPAN) ended.update { it + span.attributes.mapValues { (_, value) -> "$value" } }
    }

    override fun onStart(
        span: ReadWriteSpan,
        parentContext: Context,
    ) = Unit

    override fun onEnding(span: ReadWriteSpan) = Unit

    override fun isStartRequired(): Boolean = false

    override fun isEndRequired(): Boolean = true

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

class ProgramRunSpanAdapterTest {
    @OptIn(ExperimentalApi::class)
    @Test
    fun `a recovered run's run_code span shows what the journal replayed and what ran live`() =
        runTest(timeout = 30.seconds) {
            val letters = Letters()
            val codeMode = CodeModeTool(listOf(letters))
            val executor =
                getMockExecutor {
                    // Durable mode needs the call's id, which the mock keeps only on exact matches.
                    mockLLMProgram(PROGRAM, CALL_ID) onRequestEquals QUESTION
                    mockLLMAnswer(ANSWER) onRequestContains "\"abcd\""
                    mockLLMAnswer("unexpected request").asDefaultResponse
                }
            val storage = DurableStorage(InMemoryJournalStore(), InMemoryPersistenceStorageProvider())
            val spans = RunCodeSpans()
            val programRuns = ProgramRunSpanAdapter()
            val speller =
                SupervisedAgent("speller", String.serializer(), String.serializer()) { question, sessionId ->
                    AIAgent(
                        promptExecutor = executor,
                        agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
                        strategy = codeModeStrategy(codeMode),
                        toolRegistry = codeMode.toolRegistry,
                    ) {
                        install(OpenTelemetry) {
                            addSpanProcessor { spans }
                            addSpanAdapter(programRuns)
                            setShutdownOnAgentClose(true)
                        }
                        installDurableCodeMode(storage) { onProgramRun(programRuns) }
                    }.use { it.run(question, sessionId) }
                }

            val answer = LocalSupervisor(scope = backgroundScope).run(speller, SESSION, QUESTION)

            assertEquals(ANSWER, answer)
            // Attempt 1 ran a and b, and crashed in c; attempt 2 replayed a and b from the journal, and ran c and d.
            assertEquals(listOf("a", "b", "c", "c", "d"), letters.calls.toList())
            val recovered = spans.attributes.single { it[ProgramRunSpanAdapter.EPOCH] == "2" }
            assertEquals("$SESSION:$CALL_ID", recovered[ProgramRunSpanAdapter.RUN_ID])
            assertEquals("2", recovered[ProgramRunSpanAdapter.REPLAYED_CALLS])
            assertEquals("2", recovered[ProgramRunSpanAdapter.LIVE_CALLS])
            assertEquals("false", recovered[ProgramRunSpanAdapter.RECORDED_OUTPUT])
        }
}
