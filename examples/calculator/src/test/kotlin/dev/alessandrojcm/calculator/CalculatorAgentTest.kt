package dev.alessandrojcm.calculator

import ai.koog.agents.core.tools.reflect.ToolFromCallable
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import dev.alessandrojcm.examples.support.OpenCodeGo
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.reflect.KParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val EXPRESSION = "(10 + 20) * (5 + 5) / (2 - 11)"

/** Computes [EXPRESSION] with five calls: three in parallel, then two that depend on them. */
private val PROGRAM =
    """
    const [a, b, c] = await Promise.all([
      tools.plus({ a: 10, b: 20 }), tools.plus({ a: 5, b: 5 }), tools.minus({ a: 2, b: 11 }),
    ])
    return tools.divide({ a: await tools.multiply({ a, b }), b: c })
    """.trimIndent()

private val PROGRAM_TOOLS = listOf("divide", "minus", "multiply", "plus", "plus")

class CalculatorAgentTest {
    private val toolsByName = CalculatorTools().asTools().associateBy { it.name }

    /** Builds the (tool, args) pair the mock LLM emits as a tool call for a two-operand calculator tool. */
    private fun call(
        name: String,
        a: Double,
        b: Double,
    ): Pair<ToolFromCallable<*>, ToolFromCallable.Args> {
        val tool = toolsByName.getValue(name)
        val (first, second) = tool.callable.parameters.filter { it.kind == KParameter.Kind.VALUE }
        return tool to ToolFromCallable.Args(mapOf(first to a, second to b))
    }

    /** An LLM that answers [EXPRESSION] with [PROGRAM], then with text. */
    private fun codeModeExecutor(): PromptExecutor =
        getMockExecutor {
            mockLLMProgram(PROGRAM) onRequestEquals EXPRESSION
            mockLLMAnswer("The result is -33.33").asDefaultResponse
        }

    @Test
    fun `runs parallel tool calls and finishes on the assistant's text answer`() =
        runTest {
            val executor =
                getMockExecutor {
                    mockLLMToolCall(
                        listOf(call("plus", 10.0, 20.0), call("plus", 5.0, 5.0), call("minus", 2.0, 11.0)),
                    ) onRequestEquals EXPRESSION
                    mockLLMAnswer("The result is -33.33").asDefaultResponse
                }
            val toolResults = mutableListOf<String>()

            val result =
                calculatorAgent(executor, OpenCodeGo.deepSeekV41Flash.model) {
                    handleEvents {
                        onToolCallCompleted { toolResults += checkNotNull(it.toolResult).toString() }
                    }
                }.use { it.run(EXPRESSION) }

            assertEquals("The result is -33.33", result)
            // Parallel execution completes in any order.
            assertEquals(listOf("-9.0", "10.0", "30.0"), toolResults.sorted())
        }

    @Test
    fun `in code mode the LLM sees only run_code, and Koog sees every call its program makes`() =
        runTest {
            val toolsOffered = mutableListOf<List<String>>()
            val toolsStarted = ConcurrentLinkedQueue<String>()
            val toolResults = ConcurrentLinkedQueue<Pair<String, String>>()

            val result =
                calculatorAgent(
                    codeModeExecutor(),
                    OpenCodeGo.deepSeekV41Flash.model,
                    mode = CalculatorMode.CODE_MODE,
                ) {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name } }
                        onToolCallStarting { toolsStarted += it.toolName }
                        onToolCallCompleted { toolResults += it.toolName to checkNotNull(it.toolResult).toString() }
                    }
                }.use { it.run(EXPRESSION) }

            assertEquals("The result is -33.33", result)
            assertEquals(listOf(listOf(CodeModeTool.DEFAULT_NAME), listOf(CodeModeTool.DEFAULT_NAME)), toolsOffered)
            // run_code starts first; its program's calls follow, the first three in any order.
            assertEquals(CodeModeTool.DEFAULT_NAME, toolsStarted.first())
            assertEquals(PROGRAM_TOOLS, toolsStarted.drop(1).sorted())
            assertTrue("-33.333333333333336" in toolResults.toMap().getValue(CodeModeTool.DEFAULT_NAME), "$toolResults")
        }
}
