package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** The intended setup: one code-mode tool over the leaf tools, its registry, and the code-mode strategy. */
private fun codeModeAgent(installFeatures: GraphAIAgent.FeatureContext.() -> Unit): GraphAIAgent<String, String> {
    val codeMode = CodeModeTool(Arithmetic().asTools())
    val executor =
        getMockExecutor {
            mockLLMProgram(PROGRAM) onRequestEquals QUESTION
            mockLLMAnswer("-33.33").asDefaultResponse
        }
    return AIAgent(
        promptExecutor = executor,
        agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
        strategy = codeModeStrategy(codeMode),
        toolRegistry = codeMode.toolRegistry,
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
            assertEquals(listOf(listOf(CodeModeTool.DEFAULT_NAME), listOf(CodeModeTool.DEFAULT_NAME)), toolsOffered)
            // run_code starts first; its program's calls follow, the first three in any order.
            assertEquals(CodeModeTool.DEFAULT_NAME, toolsStarted.first())
            assertEquals(PROGRAM_TOOLS, toolsStarted.drop(1).sorted())
            assertTrue("-33.333333333333336" in toolResults.toMap().getValue(CodeModeTool.DEFAULT_NAME), "$toolResults")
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

            val expectedTools = (listOf(CodeModeTool.DEFAULT_NAME) + PROGRAM_TOOLS).sorted()
            val toolSpans =
                exporter
                    .awaitSpans { spans -> spans.count { it.name.startsWith(TOOL_SPAN_PREFIX) } >= expectedTools.size }
                    .filter { it.name.startsWith(TOOL_SPAN_PREFIX) }

            assertEquals(expectedTools, toolSpans.map { it.name.removePrefix(TOOL_SPAN_PREFIX) }.sorted())
            assertEquals(1, toolSpans.map { it.traceId }.distinct().size, "one trace for the run")
        }
}
