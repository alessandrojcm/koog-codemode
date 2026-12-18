package dev.alessandrojcm.guesser

import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.MockExecutorDSLBuilder
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.message.MessagePart
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeClock
import dev.alessandrojcm.codemode.CodeModeLimits
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.examples.support.OpenCodeGo
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private const val SECRET = 42
private const val ANSWER = "Your number is $SECRET."

/**
 * A binary search over 1..[hi], as a model would write it: ask `greaterThan` about the midpoint until one value is
 * left, confirm it with `proposeNumber` and return it. Each question depends on the answer before it.
 */
private fun searchProgram(hi: Int): String =
    """
    let lo = 1, hi = $hi
    while (lo < hi) {
      const mid = Math.floor((lo + hi) / 2)
      if ((await tools.greaterThan({ value: mid })) === "YES") {
        lo = mid + 1
      } else {
        hi = mid
      }
    }
    if ((await tools.proposeNumber({ value: lo })) === "YES") return lo
    throw new Error("could not find the number")
    """.trimIndent()

/** [searchProgram] with a typo in its last call: it asks all its questions, then fails. */
private val SEARCH_WITH_TYPO = searchProgram(DEFAULT_RANGE).replace("tools.proposeNumber", "tools.propose")

/** Counts the questions put to [user], and can make each one take [delay] of wall time, as a person would. */
private class CountingUser(
    private val user: GuesserUser,
    private val delay: Duration = Duration.ZERO,
) : GuesserUser {
    val questions = AtomicInteger()

    override fun lessThan(value: Int): Boolean = ask { user.lessThan(value) }

    override fun greaterThan(value: Int): Boolean = ask { user.greaterThan(value) }

    override fun equalTo(value: Int): Boolean = ask { user.equalTo(value) }

    private fun ask(answer: () -> Boolean): Boolean {
        val _ = questions.incrementAndGet()
        // A blocking wait on purpose: it stands in for a person at the console, whom the tool waits for the same way.
        Thread.sleep(delay.inWholeMilliseconds)
        return answer()
    }
}

/** What one agent run showed: the tools that ran, and the tool results the LLM read, in order. */
private class Observed {
    val toolsStarted = ConcurrentLinkedQueue<String>()
    val resultsReadByLLM = ConcurrentLinkedQueue<String>()

    fun install(features: GraphAIAgent.FeatureContext) =
        features.handleEvents {
            onToolCallStarting { toolsStarted += it.toolName }
            // The tool results in the prompt each LLM call sends: exactly what the model reads after its program ran.
            onLLMCallStarting { event ->
                event.prompt.messages
                    .last()
                    .parts
                    .filterIsInstance<MessagePart.Tool.Result>()
                    .forEach { resultsReadByLLM += it.output }
            }
        }
}

class GuesserAgentTest {
    /**
     * Runs the agent against [user] with a mock LLM: [llm] says how it answers [START_PROMPT] and later turns, and it
     * answers [ANSWER] otherwise. `tool` is a run_code instance to build the mock's tool calls with.
     */
    private suspend fun run(
        user: GuesserUser,
        observed: Observed,
        range: Int = DEFAULT_RANGE,
        limits: CodeModeLimits = CodeModeLimits(),
        llm: MockExecutorDSLBuilder.(tool: CodeModeTool) -> Unit,
    ): String {
        val executor =
            getMockExecutor {
                llm(guesserCodeModeTool(GuesserTool(user)))
                mockLLMAnswer(ANSWER).asDefaultResponse
            }
        val game = GuesserGame(range, codeModeLimits = limits)
        return guesserAgent(executor, OpenCodeGo.deepSeekV41Flash, user, game) {
            observed.install(this)
        }.use { it.run(START_PROMPT) }
    }

    @Test
    fun `the LLM sees only run_code, whose description lists the three questions as functions`() {
        val description = guesserCodeModeTool(GuesserTool(ScriptedGuesserUser(SECRET))).descriptor.description

        listOf("lessThan", "greaterThan", "proposeNumber").forEach { name ->
            assertTrue("- tools.$name({ value: number }): Promise<string> // Asks whether" in description, description)
        }
    }

    @Test
    fun `runs the whole binary search as one program and answers with the number`() =
        runTest {
            val observed = Observed()

            val result =
                run(ScriptedGuesserUser(SECRET), observed) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(DEFAULT_RANGE))) onRequestEquals START_PROMPT
                }

            assertEquals(ANSWER, result)
            // run_code starts first, then its program's questions: seven comparisons for 42 in 1..100, one proposal.
            assertEquals(
                listOf(CodeModeTool.NAME) + List(7) { "greaterThan" } + "proposeNumber",
                observed.toolsStarted.toList(),
            )
            // The LLM reads the program's completion value, the number, as JSON.
            assertEquals(listOf("$SECRET"), observed.resultsReadByLLM.toList())
        }

    @Test
    fun `a search of 1 to a million is still one program and one LLM round trip`() =
        runTest {
            val secret = 765_432
            val observed = Observed()

            val _ =
                run(ScriptedGuesserUser(secret), observed, range = 1_000_000) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(1_000_000))) onRequestEquals START_PROMPT
                }

            // At most ceil(log2(1_000_000)) = 20 dependent comparisons, then the proposal, all in one run_code call.
            val comparisons = observed.toolsStarted.count { it == "greaterThan" }
            assertTrue(comparisons in 19..20, "$comparisons")
            assertEquals(1, observed.toolsStarted.count { it == CodeModeTool.NAME })
            assertEquals(listOf("$secret"), observed.resultsReadByLLM.toList())
        }

    /**
     * The default timeout is wall-clock time from the program's start, as CodeModeLimits documents: time spent waiting
     * for the user counts. A user who takes 100 ms per answer exhausts a 300 ms timeout after three of the eight
     * questions.
     */
    @Test
    fun `time spent waiting for the user counts against the program's timeout`() =
        runTest {
            val user = CountingUser(ScriptedGuesserUser(SECRET), delay = 100.milliseconds)
            val observed = Observed()

            val _ =
                run(user, observed, limits = CodeModeLimits(timeout = 300.milliseconds)) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(DEFAULT_RANGE))) onRequestEquals START_PROMPT
                }

            assertTrue(user.questions.get() < 8, "${user.questions.get()}")
            val failure = observed.resultsReadByLLM.first()
            val (error, limit, blank) = failure.lines()
            assertEquals("TimeoutExceeded: Execution timed out after 300ms.", error)
            assertEquals("Limit: timeout = 300ms, wall-clock time with tool waits included.", limit)
            assertEquals("", blank)
            // The questions answered before the timeout; the one it interrupted, if any, is not among them.
            val asked = user.questions.get()
            val answered = failure.lines().count { it.startsWith("tools.greaterThan(") }
            assertTrue(answered in asked - 1..asked, failure)
        }

    /**
     * On the CPU clock the same 300 ms timeout counts the program's computing, and the user's 800 ms of answers fit
     * within the ten times as long it allows for waits; a program that loops without asking still times out.
     */
    @Test
    fun `on the CPU clock a slow user finishes the search, and a looping program still times out`() =
        runTest {
            val user = CountingUser(ScriptedGuesserUser(SECRET), delay = 100.milliseconds)
            val observed = Observed()
            val limits = CodeModeLimits(timeout = 300.milliseconds, clock = CodeModeClock.ThreadCpu)

            val result =
                run(user, observed, limits = limits) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args("let lo = 1\nwhile (lo < 100) {}")) onRequestEquals
                        START_PROMPT
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(DEFAULT_RANGE))) onRequestContains
                        "TimeoutExceeded"
                }

            assertEquals(ANSWER, result)
            val (failure, success) = observed.resultsReadByLLM.toList()
            assertTrue(failure.startsWith("TimeoutExceeded: Execution timed out after 300ms.\n"), failure)
            assertEquals("$SECRET", success)
            assertEquals(8, user.questions.get())
        }

    @Test
    fun `the console's limits let a slow user finish, and stop a program that never asks`() =
        runTest {
            val user = CountingUser(ScriptedGuesserUser(SECRET), delay = 100.milliseconds)
            val observed = Observed()
            val limits = CONSOLE_LIMITS.copy(slice = 200.milliseconds)

            val result =
                run(user, observed, limits = limits) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args("let lo = 1\nwhile (lo < 100) {}")) onRequestEquals
                        START_PROMPT
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(DEFAULT_RANGE))) onRequestContains
                        "SliceExceeded"
                }

            assertEquals(ANSWER, result)
            val (failure, success) = observed.resultsReadByLLM.toList()
            assertTrue(
                failure.startsWith("SliceExceeded: The program ran longer than 200ms without awaiting.\n"),
                failure,
            )
            assertEquals("$SECRET", success)
            assertEquals(8, user.questions.get())
        }

    @Test
    fun `without a timeout a slow user gets through the whole search`() =
        runTest {
            val user = CountingUser(ScriptedGuesserUser(SECRET), delay = 100.milliseconds)
            val observed = Observed()

            val _ =
                run(user, observed, limits = CodeModeLimits(timeout = null)) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(DEFAULT_RANGE))) onRequestEquals START_PROMPT
                }

            assertEquals(8, user.questions.get())
            assertEquals(listOf("$SECRET"), observed.resultsReadByLLM.toList())
        }

    @Test
    fun `the live run's path plays a game on any executor`() =
        runTest {
            val user = CountingUser(ScriptedGuesserUser(SECRET))
            val executor =
                getMockExecutor {
                    mockLLMToolCall(
                        guesserCodeModeTool(GuesserTool(user)),
                        CodeModeTool.Args(searchProgram(DEFAULT_RANGE)),
                    ) onRequestEquals START_PROMPT
                    mockLLMAnswer(ANSWER).asDefaultResponse
                }

            assertEquals(ANSWER, play(executor, user, GuesserGame(params = LIVE_PARAMS)))
            assertEquals(8, user.questions.get())
        }

    @Test
    fun `a program that throws is reported to the LLM, which rewrites it`() =
        runTest {
            val observed = Observed()

            val result =
                run(ScriptedGuesserUser(SECRET), observed) { tool ->
                    val wrongName = CodeModeTool.Args("return await tools.compare({ value: 50 })")
                    mockLLMToolCall(tool, wrongName) onRequestEquals START_PROMPT
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(DEFAULT_RANGE))) onRequestContains
                        "is not a function"
                }

            assertEquals(ANSWER, result)
            val (failure, success) = observed.resultsReadByLLM.toList()
            // The error kind, psychoscript's message with the tools that do exist, and the location in the program.
            assertEquals(
                "ExecutionFailure: TypeError: tools.compare is not a function. The tools are greaterThan, lessThan, " +
                    "proposeNumber.\n    at <program>:1:14",
                failure,
            )
            assertEquals("$SECRET", success)
        }

    @Test
    fun `a program that outruns its timeout is reported to the LLM, which rewrites it`() =
        runTest {
            val observed = Observed()
            val limits = CodeModeLimits(timeout = 200.milliseconds)

            val result =
                run(ScriptedGuesserUser(SECRET), observed, limits = limits) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args("let lo = 1\nwhile (lo < 100) {}")) onRequestEquals
                        START_PROMPT
                    mockLLMToolCall(tool, CodeModeTool.Args(searchProgram(DEFAULT_RANGE))) onRequestContains
                        "TimeoutExceeded"
                }

            assertEquals(ANSWER, result)
            val (failure, success) = observed.resultsReadByLLM.toList()
            assertEquals(
                "TimeoutExceeded: Execution timed out after 200ms.\n" +
                    "Limit: timeout = 200ms, wall-clock time with tool waits included.",
                failure,
            )
            assertEquals("$SECRET", success)
        }

    @Test
    fun `a rewritten program reuses the answers the failed program got`() =
        runTest {
            val user = CountingUser(ScriptedGuesserUser(SECRET))
            val observed = Observed()
            // What a model writes once it has read the failed program's answers: they leave one candidate, $SECRET.
            val proposeOnly = """return (await tools.proposeNumber({ value: $SECRET })) === "YES" ? $SECRET : null"""

            val _ =
                run(user, observed) { tool ->
                    mockLLMToolCall(tool, CodeModeTool.Args(SEARCH_WITH_TYPO)) onRequestEquals START_PROMPT
                    mockLLMToolCall(tool, CodeModeTool.Args(proposeOnly)) onRequestContains
                        "completed before the failure"
                }

            // The failed program asked 7 questions, and the LLM read their answers with its error, so its next program
            // asks only the last one: 8 questions, as many as one program that worked.
            val failure = observed.resultsReadByLLM.first()
            assertTrue(failure.startsWith("ExecutionFailure"), failure)
            assertEquals(
                7,
                Regex("""tools\.greaterThan\(\{"value":\d+\}\) returned "(YES|NO)"""").findAll(failure).count(),
            )
            assertEquals(8, user.questions.get())
            assertEquals("$SECRET", observed.resultsReadByLLM.last())
        }
}
