package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.utils.io.use
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val QUESTION = "(10 + 20) * (5 + 5) / (2 - 11)"

/** Computes [QUESTION] with five calls: three in parallel, then two that depend on them. */
private val PROGRAM =
    """
    const [a, b, c] = await Promise.all([
      tools.plus({ a: 10, b: 20 }), tools.plus({ a: 5, b: 5 }), tools.minus({ a: 2, b: 11 }),
    ])
    return tools.divide({ a: await tools.multiply({ a, b }), b: c })
    """.trimIndent()

private val PROGRAM_TOOLS = listOf("divide", "minus", "multiply", "plus", "plus")

/** Koog names a tool call's span `execute_tool <tool name>`, per the GenAI semantic conventions. */
private const val TOOL_SPAN_PREFIX = "execute_tool "

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** Keeps every span it is given. Koog's span processors export on `Dispatchers.Default`, after a span ends. */
private class CollectingSpanExporter(
    private val realTime: CoroutineDispatcher = Dispatchers.Default,
) : SpanExporter {
    private val exported = MutableStateFlow(emptyList<SpanData>())

    /** Waits, in real time, until the spans exported so far satisfy [predicate]. */
    suspend fun awaitSpans(predicate: (List<SpanData>) -> Boolean): List<SpanData> =
        withContext(realTime) { withTimeout(5.seconds) { exported.first(predicate) } }

    override fun export(spans: Collection<SpanData>): CompletableResultCode {
        exported.update { it + spans }
        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

/** The intended setup: leaf tools and code mode in the registry, a subgraph showing the LLM only code mode. */
private fun codeModeAgent(installFeatures: GraphAIAgent.FeatureContext.() -> Unit): GraphAIAgent<String, String> {
    val codeMode = CodeModeTool(Arithmetic().asTools().map { it.descriptor })
    val executor =
        getMockExecutor {
            mockLLMToolCall(codeMode, CodeModeTool.Args(PROGRAM)) onRequestEquals QUESTION
            mockLLMAnswer("-33.33").asDefaultResponse
        }
    val strategy =
        strategy<String, String>("code-mode") {
            val solve by subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
                val callLLM by nodeLLMRequest()
                val executeTools by nodeExecuteToolsInCodeMode()
                val sendToolResults by nodeLLMSendToolResults()
                edge(nodeStart forwardTo callLLM)
                edge(callLLM forwardTo executeTools onToolCalls { true })
                edge(callLLM forwardTo nodeFinish onTextMessage { true })
                edge(executeTools forwardTo sendToolResults)
                edge(sendToolResults forwardTo executeTools onToolCalls { true })
                edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
            }
            edge(nodeStart forwardTo solve)
            edge(solve forwardTo nodeFinish)
        }
    return AIAgent(
        promptExecutor = executor,
        agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
        strategy = strategy,
        toolRegistry =
            ToolRegistry {
                tools(Arithmetic())
                tool(codeMode)
            },
        installFeatures = installFeatures,
    )
}

class CodeModeGraphTest {
    @Test
    fun `the LLM sees only run_code, and Koog's events see every call its program makes`() =
        runTest {
            val toolsOffered = mutableListOf<List<String>>()
            val toolsStarted = ConcurrentLinkedQueue<String>()
            val toolResults = ConcurrentLinkedQueue<Pair<String, String>>()

            val answer =
                codeModeAgent {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name } }
                        onToolCallStarting { toolsStarted += it.toolName }
                        onToolCallCompleted { toolResults += it.toolName to checkNotNull(it.toolResult).toString() }
                    }
                }.use { it.run(QUESTION) }

            assertEquals("-33.33", answer)
            assertEquals(listOf(listOf(CodeModeTool.NAME), listOf(CodeModeTool.NAME)), toolsOffered)
            // run_code starts first; its program's calls follow, the first three in any order.
            assertEquals(CodeModeTool.NAME, toolsStarted.first())
            assertEquals(PROGRAM_TOOLS, toolsStarted.drop(1).sorted())
            assertTrue("-33.333333333333336" in toolResults.toMap().getValue(CodeModeTool.NAME), "$toolResults")
        }

    @Test
    fun `each call a program makes gets its own OpenTelemetry span`() =
        runTest {
            val exporter = CollectingSpanExporter()

            val _ =
                codeModeAgent {
                    install(OpenTelemetry) {
                        addSpanExporter(exporter)
                        setShutdownOnAgentClose(true)
                    }
                }.use { it.run(QUESTION) }

            val expectedTools = (listOf(CodeModeTool.NAME) + PROGRAM_TOOLS).sorted()
            val toolSpans =
                exporter
                    .awaitSpans { spans -> spans.count { it.name.startsWith(TOOL_SPAN_PREFIX) } >= expectedTools.size }
                    .filter { it.name.startsWith(TOOL_SPAN_PREFIX) }

            assertEquals(expectedTools, toolSpans.map { it.name.removePrefix(TOOL_SPAN_PREFIX) }.sorted())
            assertEquals(1, toolSpans.map { it.traceId }.distinct().size, "one trace for the run")
        }
}
