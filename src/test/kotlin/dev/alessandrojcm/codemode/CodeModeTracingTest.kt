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
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.serialization.typeToken
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.durable.DurableRuns
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import dev.alessandrojcm.codemode.testing.mockLLMPrograms
import io.opentelemetry.kotlin.ExperimentalApi
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SESSION = "session-1"
private const val TASK = "Tag three times in each of two programs"

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** A tool that returns the program tag it is given, and keeps where each of its calls came from. */
private class Tagger :
    ToolBase<Tagger.Args, String>(typeToken<Args>(), typeToken<String>(), "tag", "Returns its tag.") {
    @Serializable
    data class Args(
        val program: String,
    )

    val origins = ConcurrentLinkedQueue<Pair<String, ProgramCall?>>()

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        origins += args.program to CodeModeTool.programCallOf(metadata)
        return args.program
    }
}

/** Three concurrent calls of `tag` with [tag]. */
private fun taggingProgram(tag: String): String =
    """return Promise.all([1, 2, 3].map(() => tools.tag({ program: "$tag" })))"""

/** One response with a code-mode call per program, run in parallel; the calls get ids `call-0`, `call-1`, …. */
private fun parallelAgent(
    codeMode: CodeModeTool,
    programs: List<String>,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit,
): GraphAIAgent<String, String> =
    AIAgent(
        promptExecutor =
            getMockExecutor {
                mockLLMPrograms(programs) onRequestEquals TASK
                mockLLMAnswer("done").asDefaultResponse
            },
        agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
        strategy =
            strategy("parallel-programs") {
                val solve by subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
                    val callLLM by nodeLLMRequest()
                    val executeTools by nodeExecuteTools(parallel = true)
                    val sendToolResults by nodeLLMSendToolResults()
                    edge(nodeStart forwardTo callLLM)
                    // Koog's mock gives the calls of a multi-call response no ids; a real LLM does.
                    edge(
                        callLLM forwardTo executeTools onToolCalls { true } transformed { calls ->
                            ToolCalls(calls.toolCalls.mapIndexed { i, call -> call.copy(id = "call-$i") })
                        },
                    )
                    edge(callLLM forwardTo nodeFinish onTextMessage { true })
                    edge(executeTools forwardTo sendToolResults)
                    edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
                }
                nodeStart then solve then nodeFinish
            },
        toolRegistry = codeMode.toolRegistry,
        installFeatures = installFeatures,
    )

/** What Koog's events said of one tool call. */
private class StartedCall(
    val eventId: String,
    val pathEnd: String,
    val toolCallId: String?,
    val args: String,
)

class CodeModeTracingTest {
    @Test
    fun `with CodeModeTracing, each of two parallel programs' calls is tied to its own code-mode call`() =
        runTest {
            val tagger = Tagger()
            val codeMode = CodeModeTool(listOf(tagger))
            val runCodes = ConcurrentHashMap<String, StartedCall>()
            val leaves = ConcurrentLinkedQueue<StartedCall>()

            val _ =
                parallelAgent(codeMode, listOf(taggingProgram("first"), taggingProgram("second"))) {
                    handleEvents {
                        onToolCallStarting { event ->
                            val call =
                                StartedCall(
                                    event.eventId,
                                    event.executionInfo.partName,
                                    event.toolCallId,
                                    event.toolArgs.toString(),
                                )
                            if (event.toolName ==
                                CodeModeTool.DEFAULT_NAME
                            ) {
                                runCodes[event.eventId] = call
                            } else {
                                leaves += call
                            }
                        }
                    }
                    install(CodeModeTracing)
                }.use { it.run(TASK, SESSION) }

            assertEquals(2, runCodes.size)
            assertEquals(6, leaves.size)
            // In Koog's events: a call's execution path ends in its code-mode call's event id, and its id, the call
            // key, starts with the run id made of that code-mode call's tool-call id.
            leaves.forEach { leaf ->
                val runCode = checkNotNull(runCodes[leaf.pathEnd]) { "${leaf.args} is not below a run_code call" }
                val tag = if ("first" in leaf.args) "first" else "second"
                assertTrue(tag in runCode.args, "${leaf.args} is below ${runCode.args}")
                val runId = DurableRuns.runId(SESSION, checkNotNull(runCode.toolCallId))
                assertTrue(checkNotNull(leaf.toolCallId).startsWith("$runId:"), "${leaf.toolCallId} in $runId")
            }
            // In the tool's metadata: the code-mode call and run each call came from.
            val byProgram = tagger.origins.groupBy({ it.first }, { checkNotNull(it.second) })
            mapOf("first" to "call-0", "second" to "call-1").forEach { (tag, callId) ->
                val origins = byProgram.getValue(tag)
                val runId = DurableRuns.runId(SESSION, callId)
                assertEquals(
                    setOf(ProgramCallOrigin(CodeModeTool.DEFAULT_NAME, callId, runId)),
                    origins.map { it.origin() }.toSet(),
                )
                assertEquals(setOf(0L, 1L, 2L), origins.map { it.callIndex }.toSet())
                origins.forEach {
                    assertTrue(it.callKey.startsWith("$runId:") && it.callKey.endsWith(":${it.callIndex}"), it.callKey)
                }
            }
        }

    @Test
    fun `without CodeModeTracing, a program's calls know their code-mode tool but not its call`() =
        runTest {
            val tagger = Tagger()
            val codeMode = CodeModeTool(listOf(tagger), name = "run_tags")

            val _ =
                AIAgent(
                    promptExecutor =
                        getMockExecutor {
                            mockLLMProgram(taggingProgram("only"), "call-1", "run_tags") onRequestEquals TASK
                            mockLLMAnswer("done").asDefaultResponse
                        },
                    agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
                    strategy = codeModeStrategy(codeMode),
                    toolRegistry = codeMode.toolRegistry,
                ).use { it.run(TASK, SESSION) }

            val origins = tagger.origins.map { checkNotNull(it.second) }
            assertEquals(3, origins.size)
            val runId = origins.map { it.runId }.distinct().single()
            assertTrue(Regex("[0-9a-f]{32}").matches(runId), runId)
            origins.forEach { origin ->
                assertEquals("run_tags", origin.codeModeToolName)
                assertNull(origin.codeModeCallId)
                assertTrue(Regex("""$runId:[0-9a-f]{16}:${origin.callIndex}""").matches(origin.callKey), origin.callKey)
            }
        }

    @OptIn(ExperimentalApi::class)
    @Test
    fun `with CodeModeTracing, a program's spans are children of its run_code span`() =
        runTest {
            val collector = CollectingSpanProcessor()
            val tagger = Tagger()
            val codeMode = CodeModeTool(listOf(tagger))

            val _ =
                parallelAgent(codeMode, listOf(taggingProgram("first"), taggingProgram("second"))) {
                    install(OpenTelemetry) {
                        addSpanProcessor { collector }
                        setShutdownOnAgentClose(true)
                    }
                    install(CodeModeTracing)
                }.use { it.run(TASK, SESSION) }

            val toolSpans = collector.spans.filter { it.name.startsWith(TOOL_SPAN_PREFIX) }
            val (runCodes, leaves) = toolSpans.partition { it.name == TOOL_SPAN_PREFIX + CodeModeTool.DEFAULT_NAME }
            assertEquals(2, runCodes.size)
            assertEquals(6, leaves.size)
            // Each run_code span has three children, its program's calls.
            assertEquals(runCodes.map { it.spanId }.toSet(), leaves.map { it.parentSpanId }.toSet())
            assertEquals(
                listOf(3, 3),
                leaves
                    .groupingBy { it.parentSpanId }
                    .eachCount()
                    .values
                    .toList(),
            )
        }

    @OptIn(ExperimentalApi::class)
    @Test
    fun `without CodeModeTracing, a program's spans are siblings of its run_code span`() =
        runTest {
            val collector = CollectingSpanProcessor()
            val codeMode = CodeModeTool(listOf(Tagger()))

            val _ =
                parallelAgent(codeMode, listOf(taggingProgram("only"))) {
                    install(OpenTelemetry) {
                        addSpanProcessor { collector }
                        setShutdownOnAgentClose(true)
                    }
                }.use { it.run(TASK, SESSION) }

            val toolSpans = collector.spans.filter { it.name.startsWith(TOOL_SPAN_PREFIX) }
            val (runCode, leaves) = toolSpans.partition { it.name == TOOL_SPAN_PREFIX + CodeModeTool.DEFAULT_NAME }
            assertEquals(3, leaves.size)
            assertEquals(setOf(runCode.single().parentSpanId), leaves.map { it.parentSpanId }.toSet())
        }
}

/** The part of a [ProgramCall] that is the same for every call of one program run. */
private data class ProgramCallOrigin(
    val codeModeTool: String,
    val codeModeCallId: String?,
    val runId: String,
)

private fun ProgramCall.origin() = ProgramCallOrigin(codeModeToolName, codeModeCallId, runId)
