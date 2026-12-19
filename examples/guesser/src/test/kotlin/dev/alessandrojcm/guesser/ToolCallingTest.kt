package dev.alessandrojcm.guesser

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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val SECRET = 42
private const val ANSWER = "Your number is $SECRET."

/** The questions a binary search of 1..[DEFAULT_RANGE] for [SECRET] asks, as (tool, value), one per LLM turn. */
private val QUESTIONS: List<Pair<String, Int>> =
    buildList {
        var lo = 1
        var hi = DEFAULT_RANGE
        while (lo < hi) {
            val mid = (lo + hi) / 2
            add("greaterThan" to mid)
            if (SECRET > mid) lo = mid + 1 else hi = mid
        }
        add("proposeNumber" to lo)
    }

/** The same search as a code-mode program. */
private val SEARCH_PROGRAM =
    """
    let lo = 1, hi = $DEFAULT_RANGE
    while (lo < hi) {
      const mid = Math.floor((lo + hi) / 2)
      if ((await tools.greaterThan({ value: mid })) === "YES") lo = mid + 1
      else hi = mid
    }
    if ((await tools.proposeNumber({ value: lo })) === "YES") return lo
    throw new Error("could not find the number")
    """.trimIndent()

private val toolsByName = GuesserTool(ScriptedGuesserUser(SECRET)).asTools().associateBy { it.name }

/** The (tool, args) pair the mock LLM emits as a call to the question [name] about [value]. */
private fun call(
    name: String,
    value: Int,
): Pair<ToolFromCallable<*>, ToolFromCallable.Args> {
    val tool = toolsByName.getValue(name)
    val parameter = tool.callable.parameters.single { it.kind == KParameter.Kind.VALUE }
    return tool to ToolFromCallable.Args(mapOf(parameter to value))
}

/**
 * An LLM that plays the tool-calling game: its n-th turn asks [questions]' n-th question, one per turn as the model
 * waits for each answer, and once they are all asked it answers [answer].
 */
private fun toolCallingExecutor(
    questions: List<Pair<String, Int>> = QUESTIONS,
    answer: String = ANSWER,
): PromptExecutor {
    val turn = AtomicInteger()
    return getMockExecutor {
        questions.forEachIndexed { index, (name, value) ->
            val (tool, args) = call(name, value)
            mockLLMToolCall(tool, args) onCondition { _ ->
                (turn.get() == index).also { if (it) turn.incrementAndGet() }
            }
        }
        mockLLMAnswer(answer).asDefaultResponse
    }
}

class ToolCallingTest {
    @Test
    fun `the search asks seven comparisons and one proposal`() {
        assertEquals(List(7) { "greaterThan" } + "proposeNumber", QUESTIONS.map { it.first })
        assertEquals("proposeNumber" to SECRET, QUESTIONS.last())
    }

    @Test
    fun `in tool calling the LLM sees the three questions and asks one per round trip`() =
        runTest {
            val toolsOffered = mutableListOf<Set<String>>()
            val toolsStarted = ConcurrentLinkedQueue<String>()
            val game = GuesserGame(mode = GuesserMode.TOOL_CALLING)

            val result =
                guesserAgent(
                    toolCallingExecutor(),
                    OpenCodeGo.deepSeekV41Flash.model,
                    ScriptedGuesserUser(SECRET),
                    game,
                ) {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name }.toSet() }
                        onToolCallStarting { toolsStarted += it.toolName }
                    }
                }.use { it.run(START_PROMPT) }

            assertEquals(ANSWER, result)
            // One LLM call per question, then one for the answer, each offered the questions and not run_code.
            assertEquals(List(QUESTIONS.size + 1) { setOf("greaterThan", "lessThan", "proposeNumber") }, toolsOffered)
            assertEquals(QUESTIONS.map { it.first }, toolsStarted.toList())
        }

    @Test
    fun `Main's play runs either mode`() =
        runTest {
            val toolCalling = GuesserGame(params = LIVE_PARAMS, mode = GuesserMode.TOOL_CALLING)
            assertEquals(ANSWER, play(toolCallingExecutor(), ScriptedGuesserUser(SECRET), toolCalling))
        }

    @Test
    fun `a game is guessed when the secret was confirmed and the answer names it`() {
        assertTrue(guessedCorrectly("Your number is 42.", SECRET, confirmed = true))
        assertTrue(guessedCorrectly("42", SECRET, confirmed = true))
        assertTrue(guessedCorrectly("I found it: **42**!", SECRET, confirmed = true))
        // An answer that names the number without having confirmed it.
        assertFalse(guessedCorrectly("Your number is 42.", SECRET, confirmed = false))
        // A confirmed game whose answer names another number, or the secret only inside one.
        assertFalse(guessedCorrectly("Your number is 43.", SECRET, confirmed = true))
        assertFalse(guessedCorrectly("Your number is 142.", SECRET, confirmed = true))
        assertFalse(guessedCorrectly("Your number is 42.5.", SECRET, confirmed = true))
        assertFalse(guessedCorrectly("Your number is -42.", SECRET, confirmed = true))
    }

    @Test
    fun `the user remembers whether the secret was proposed`() {
        val user = ConfirmingUser(SECRET)
        assertFalse(user.equalTo(SECRET + 1))
        assertFalse(user.wasConfirmed)
        assertTrue(user.equalTo(SECRET))
        assertTrue(user.wasConfirmed)
    }

    @Test
    fun `Compare's run measures both modes with the same check`() =
        runTest {
            val llm = OpenCodeGo.deepSeekV41Flash

            val toolCalling = measuredRun(toolCallingExecutor(), SECRET, DEFAULT_RANGE, GuesserMode.TOOL_CALLING, llm)
            assertTrue(toolCalling.outcome.correct, toolCalling.outcome.answer)
            assertEquals(QUESTIONS.size + 1, toolCalling.stats.llmCallCount)
            assertEquals(QUESTIONS.size, toolCalling.stats.llmToolCallCount)
            assertEquals(0, toolCalling.stats.programCount)
            assertEquals(QUESTIONS.size, toolCalling.stats.leafToolRunCount)

            val codeModeExecutor =
                getMockExecutor {
                    mockLLMProgram(SEARCH_PROGRAM) onRequestEquals START_PROMPT
                    mockLLMAnswer(ANSWER).asDefaultResponse
                }
            val codeMode = measuredRun(codeModeExecutor, SECRET, DEFAULT_RANGE, GuesserMode.CODE_MODE, llm)
            assertTrue(codeMode.outcome.correct, codeMode.outcome.answer)
            assertEquals(2, codeMode.stats.llmCallCount)
            assertEquals(1, codeMode.stats.llmToolCallCount)
            assertEquals(1, codeMode.stats.programCount)
            assertEquals(QUESTIONS.size, codeMode.stats.leafToolRunCount)
            assertEquals(
                mapOf("greaterThan" to 7, "proposeNumber" to 1, CodeModeTool.DEFAULT_NAME to 1),
                codeMode.stats.toolRunsByName,
            )
        }

    @Test
    fun `a run that names the secret without proposing it is not correct`() =
        runTest {
            val unconfirmed = QUESTIONS.dropLast(1)

            val run =
                measuredRun(
                    toolCallingExecutor(unconfirmed),
                    SECRET,
                    DEFAULT_RANGE,
                    GuesserMode.TOOL_CALLING,
                    OpenCodeGo.deepSeekV41Flash,
                )

            assertEquals(ANSWER, run.outcome.answer)
            assertFalse(run.outcome.correct)
        }
}
