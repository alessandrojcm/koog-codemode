package dev.alessandrojcm.codemode

import ai.koog.agents.core.tools.reflect.ToolSet
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A loop that never ends and never awaits. */
private const val SPIN = "while (true) {}"

/** Four sequential naps of 100 ms: 400 ms of waiting on a tool, and almost no computing. */
private const val SLOW_TOOLS =
    "let total = 0\nfor (let i = 0; i < 4; i++) total += await tools.nap({ ms: 100 })\nreturn total"

class CodeModeLimitsTest {
    /** Runs [program] as [nodeExecuteToolsInCodeMode] would, under [limits], with [toolSet]'s tools. */
    private suspend fun run(
        program: String,
        limits: CodeModeLimits,
        toolSet: ToolSet = Arithmetic(),
    ): String {
        val codeMode = CodeModeTool(toolSet.asTools().map { it.descriptor }, limits)
        return withContext(CodeModeEnvironment(RecordingEnvironment(toolSet))) {
            codeMode.run(CodeModeTool.Args(program.trimIndent())).render()
        }
    }

    @Test
    fun `a program under every limit runs as before`() =
        runTest {
            val limits =
                CodeModeLimits(
                    timeout = 5.seconds,
                    clock = CodeModeClock.ThreadCpu,
                    slice = 2.seconds,
                    maxSteps = 100_000,
                    maxHeapBytes = 16L * 1024 * 1024,
                    maxToolCalls = 3,
                    maxConcurrentToolCalls = 2,
                )

            val result =
                run(
                    """
                    const [a, b] = await Promise.all([tools.plus({ a: 1, b: 2 }), tools.plus({ a: 3, b: 4 })])
                    return tools.multiply({ a, b })
                    """,
                    limits,
                )

            assertEquals("21", result)
        }

    @Test
    fun `the wall-clock timeout counts time spent waiting for tools`() =
        runTest {
            val result = run(SLOW_TOOLS, CodeModeLimits(timeout = 250.milliseconds), Sleeper())

            // Then the naps that finished in time, which depend on the machine's speed.
            assertTrue(
                result.startsWith(
                    "TimeoutExceeded: Execution timed out after 250ms.\n" +
                        "Limit: timeout = 250ms, wall-clock time with tool waits included.",
                ),
                result,
            )
        }

    @Test
    fun `on the CPU clock, waits on tools fit within ten times the timeout, and a loop still times out`() =
        runTest {
            val limits = CodeModeLimits(timeout = 250.milliseconds, clock = CodeModeClock.ThreadCpu)

            assertEquals("400", run(SLOW_TOOLS, limits, Sleeper()))
            assertEquals(
                "TimeoutExceeded: Execution timed out after 250ms.\n" +
                    "Limit: timeout = 250ms, CPU time, with tool waits allowed up to ten times the limit.",
                run(SPIN, limits),
            )
        }

    @Test
    fun `a slice stops a loop that never awaits, and lets waits on tools take as long as they take`() =
        runTest {
            val limits = CodeModeLimits(timeout = null, slice = 150.milliseconds)

            assertEquals("400", run(SLOW_TOOLS, limits, Sleeper()))
            assertEquals(
                "SliceExceeded: The program ran longer than 150ms without awaiting.\n" +
                    "Limit: slice = 150ms of computing between two tool results, wall-clock time with tool waits " +
                    "included.",
                run(SPIN, limits),
            )
        }

    @Test
    fun `maxSteps stops a program that takes too many steps`() =
        runTest {
            val limits = CodeModeLimits(maxSteps = 10_000)
            val loop = { n: Int -> "let total = 0\nfor (let i = 0; i < $n; i++) total += i\nreturn total" }

            assertEquals("4950", run(loop(100), limits))
            assertEquals(
                "StepExceeded: The program ran more than 10000 steps.\nLimit: maxSteps = 10000.",
                run(loop(1_000_000), limits),
            )
        }

    @Test
    fun `maxHeapBytes stops a program that holds too much`() =
        runTest {
            val limits = CodeModeLimits(maxHeapBytes = 1024L * 1024)
            val build = { n: Int ->
                "const items = []\nfor (let i = 0; i < $n; i++) items.push({ i })\nreturn items.length"
            }

            assertEquals("100", run(build(100), limits))
            val result = run(build(1_000_000), limits)
            assertTrue(result.startsWith("MemoryLimitExceeded: Execution exceeded its memory limit of 1048576 bytes."))
            assertTrue(result.endsWith("\nLimit: maxHeapBytes = 1048576."), result)
        }

    @Test
    fun `maxToolCalls refuses the calls past it without running them`() =
        runTest {
            val sleeper = Sleeper()
            val calls = { n: Int -> "for (let i = 0; i < $n; i++) await tools.nap({ ms: 1 })\nreturn $n" }

            assertEquals("2", run(calls(2), CodeModeLimits(maxToolCalls = 2), sleeper))
            assertEquals(2, sleeper.calls.get())

            val refused = Sleeper()
            val expected =
                """
                ToolCallLimitExceeded: Error: The program made more than 2 tool calls; tools.nap was not called.
                    at <program>:1:35
                Limit: maxToolCalls = 2 per program.

                2 tool calls completed before the failure, and their effects took place; reuse their results instead of calling again:
                tools.nap({"ms":1}) returned 1
                tools.nap({"ms":1}) returned 1
                """.trimIndent()
            assertEquals(expected, run(calls(3), CodeModeLimits(maxToolCalls = 2), refused))
            assertEquals(2, refused.calls.get())
        }

    @Test
    fun `a program can catch a refused call and go on without it`() =
        runTest {
            val result =
                run(
                    """
                    const first = await tools.plus({ a: 1, b: 1 })
                    try {
                      await tools.plus({ a: 2, b: 2 })
                      return "not refused"
                    } catch (error) {
                      return [first, error instanceof Error, error.message]
                    }
                    """,
                    CodeModeLimits(maxToolCalls = 1),
                )

            assertEquals("""[2,true,"The program made more than 1 tool calls; tools.plus was not called."]""", result)
        }

    @Test
    fun `maxConcurrentToolCalls holds the calls past it until others finish`() =
        runTest {
            val sleeper = Sleeper()
            val program =
                "const naps = await Promise.all(Array.from({ length: 12 }, () => tools.nap({ ms: 20 })))\n" +
                    "return naps.length"

            assertEquals("12", run(program, CodeModeLimits(maxConcurrentToolCalls = 3), sleeper))
            assertEquals(12, sleeper.calls.get())
            assertEquals(3, sleeper.maxRunning.get())
        }

    @Test
    fun `limits must be positive and at least a millisecond`() {
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeLimits(timeout = 500.microseconds) }
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeLimits(slice = 0.milliseconds) }
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeLimits(maxSteps = 0) }
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeLimits(maxHeapBytes = 0) }
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeLimits(maxToolCalls = -1) }
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeLimits(maxConcurrentToolCalls = 0) }
    }
}
