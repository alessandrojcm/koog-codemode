package dev.alessandrojcm.codemode

import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.GenericAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.validate
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.kotlinx.KotlinxSerializer
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * Koog's own environment over [tools], recording each call it runs: what the agent's environment does, minus the
 * events.
 */
internal class RecordingEnvironment(
    tools: List<ToolBase<*, *>>,
) : AIAgentEnvironment {
    constructor(toolSet: ToolSet) : this(toolSet.asTools())

    private val environment =
        GenericAgentEnvironment(
            agentId = "test",
            logger = KotlinLogging.logger {},
            toolRegistry = ToolRegistry { tools.forEach { tool(it) } },
            serializer = KotlinxSerializer(),
        )
    val calls = ConcurrentLinkedQueue<String>()

    override suspend fun executeTool(toolCall: MessagePart.Tool.Call): ReceivedToolResult =
        executeTool(toolCall, ToolCallMetadata.EMPTY)

    override suspend fun executeTool(
        toolCall: MessagePart.Tool.Call,
        metadata: ToolCallMetadata,
    ): ReceivedToolResult {
        calls += "${toolCall.tool}${toolCall.args}"
        return environment.executeTool(toolCall, metadata)
    }

    override suspend fun reportProblem(exception: Throwable) = environment.reportProblem(exception)
}

class CodeModeToolTest {
    private val calculator = RecordingEnvironment(Arithmetic())

    /** Runs [program] as an agent would, with [environment] running its calls. */
    private suspend fun runProgram(
        program: String,
        toolSet: ToolSet,
        environment: AIAgentEnvironment = RecordingEnvironment(toolSet),
    ): String {
        val codeMode = CodeModeTool(toolSet.asTools())
        return codeMode.runForResult(program.trimIndent(), environment).render()
    }

    private suspend fun run(program: String): String = runProgram(program, Arithmetic(), calculator)

    @Test
    fun `refuses to run outside an agent run`() =
        runTest {
            val codeMode = CodeModeTool(Arithmetic().asTools())

            val _ =
                assertFailsWith<IllegalStateException> {
                    codeMode.execute(CodeModeTool.Args("return 1"), ToolCallMetadata.EMPTY)
                }
        }

    @Test
    fun `tool calls run in the caller's coroutine context`() =
        runTest {
            val result =
                withContext(CoroutineName("agent-run")) { runProgram("return tools.coroutineName()", ScopeProbe()) }

            assertEquals("\"agent-run\"", result)
        }

    @Test
    fun `cancelling the caller cancels the program's pending tool calls`() =
        runTest(timeout = 10.seconds) {
            val probe = ScopeProbe()
            // Cancelled before it can return anything.
            val run = launch { val _ = runProgram("return await tools.hang()", probe) }

            probe.hangStarted.await()
            run.cancel()

            probe.hangCancelled.await()
            run.join()
        }

    @Test
    fun `calls the program never awaits are cancelled when it ends`() =
        runTest(timeout = 10.seconds) {
            val probe = ScopeProbe()
            val result =
                runProgram(
                    """
                    tools.hang()
                    await tools.coroutineName()
                    return 1
                    """,
                    probe,
                )

            assertEquals("1", result)
            probe.hangCancelled.await()
        }

    @Test
    fun `a program chains tool calls and returns its value as JSON`() =
        runTest {
            val result =
                run(
                    """
                    const [left, right, divisor] = await Promise.all([
                      tools.plus({ a: 10, b: 20 }),
                      tools.plus({ a: 5, b: 5 }),
                      tools.minus({ a: 2, b: 11 }),
                    ])
                    const product = await tools.multiply({ a: left, b: right })
                    return tools.divide({ a: product, b: divisor })
                    """,
                )

            assertEquals("-33.333333333333336", result)
            assertEquals(
                listOf("""divide{"a":300,"b":-9}""", """minus{"a":2,"b":11}""", """multiply{"a":30,"b":10}""") +
                    listOf("""plus{"a":10,"b":20}""", """plus{"a":5,"b":5}"""),
                calculator.calls.sorted(),
            )
        }

    @Test
    fun `many concurrent tool calls all complete`() =
        runTest {
            val result =
                run(
                    """
                    const sums = await Promise.all(Array.from({ length: 200 }, (_, i) => tools.plus({ a: i, b: 1 })))
                    return sums.reduce((total, sum) => total + sum, 0)
                    """,
                )

            assertEquals("20100", result)
        }

    @Test
    fun `a tool's validation failure reaches the program as its message`() =
        runTest {
            val result =
                run(
                    """
                    try {
                      return await tools.divide({ a: 1, b: 0 })
                    } catch (error) {
                      return error.message
                    }
                    """,
                )

            assertEquals("\"Division by zero\"", result)
        }

    @Test
    fun `logs come back after the value`() =
        runTest {
            val result = run("""console.log("adding"); return tools.plus({ a: 1, b: 2 })""")

            val expected =
                """
                3

                console output:
                adding
                """.trimIndent()
            assertEquals(expected, result)
        }

    @Test
    fun `a syntax error is reported to the LLM rather than thrown`() =
        runTest {
            val result = run("return (")

            assertTrue(result.startsWith("ParseError: "), result)
        }

    @Test
    fun `programs have no ambient I O`() =
        runTest {
            // `require` exists, but only reaches modules the host registers, and this runtime registers none.
            val result =
                run(
                    """
                    const load = (name) => { try { require(name); return "loaded" } catch { return "refused" } }
                    return [typeof fetch, typeof process, typeof setTimeout, load("fs"), load("child_process")]
                    """,
                )

            assertEquals("""["undefined","undefined","undefined","refused","refused"]""", result)
        }

    @Test
    fun `a tool's result reaches the program as the JSON value Koog encodes it to`() =
        runTest {
            val shapes = ResultShapes()
            val result =
                runProgram(
                    """
                    const [word, count, flag, point, list, nothing, missing] = await Promise.all([
                      tools.word(), tools.count(), tools.flag(), tools.point(), tools.list(), tools.nothing(),
                      tools.missing(),
                    ])
                    let failure
                    try { await tools.broken() } catch (error) { failure = [error instanceof Error, error.message] }
                    let thrown
                    try { await tools.throwing() } catch (error) { thrown = error.message.includes("disk full") }
                    return [
                      typeof word, typeof count, typeof flag, typeof point, point.x, Array.isArray(list), list[1],
                      nothing, missing, failure, thrown,
                    ]
                    """,
                    shapes,
                )

            val expected = """["string","number","boolean","object",1,true,"b",{},null,[true,"Out of stock"],true]"""
            assertEquals(expected, result)
            assertEquals(1, shapes.nothingCalls.get())
        }
}

@Serializable
internal data class Point(
    val x: Int,
    val y: Int,
)

/** Tools returning each kind of result, for how a program receives them. */
@LLMDescription("Result shapes")
internal class ResultShapes(
    private val word: String = "hello",
    private val count: Int = 3,
    private val flag: Boolean = true,
    private val list: List<String> = listOf("a", "b"),
    private val point: Point = Point(1, 2),
    private val missing: String? = null,
) : ToolSet {
    /** How many times `nothing` was called. */
    val nothingCalls = AtomicInteger()

    @LLMDescription("Returns a string.")
    @Tool
    fun word(): String = word

    @LLMDescription("Returns a number.")
    @Tool
    fun count(): Int = count

    @LLMDescription("Returns a boolean.")
    @Tool
    fun flag(): Boolean = flag

    @LLMDescription("Returns a list.")
    @Tool
    fun list(): List<String> = list

    @LLMDescription("Returns a data class.")
    @Tool
    fun point(): Point = point

    @LLMDescription("Returns nothing.")
    @Tool
    fun nothing() {
        val _ = nothingCalls.incrementAndGet()
    }

    @LLMDescription("Returns null.")
    @Tool
    fun missing(): String? = missing

    @LLMDescription("Fails.")
    @Tool
    fun broken(): String {
        validate(false) { "Out of stock" }
        return "unreachable"
    }

    @LLMDescription("Throws an exception, which Koog turns into a failed call rather than ending the agent run.")
    @Tool
    fun throwing(): String = error("disk full")
}
