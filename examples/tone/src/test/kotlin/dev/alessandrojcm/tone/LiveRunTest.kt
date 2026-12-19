package dev.alessandrojcm.tone

import ai.koog.agents.core.tools.reflect.ToolFromCallable
import ai.koog.agents.testing.tools.getMockExecutor
import dev.alessandrojcm.codemode.CodeModeTool
import kotlinx.coroutines.test.runTest
import kotlin.reflect.KParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a correct answer about [DEMO_DOCUMENT] says. */
private const val DEMO_ANSWER = "Overall the review is negative: 5 positive, 7 negative and 3 neutral sentences."

/** The paths `mise run tone` and `mise run tone:compare` take, on a mock executor instead of OpenCode Go. */
class LiveRunTest {
    @Test
    fun `the demo document is mostly negative`() {
        val expected = summarize(DEMO_DOCUMENT)
        assertEquals(mapOf(Tone.POSITIVE to 5, Tone.NEGATIVE to 7, Tone.NEUTRAL to 3), expected.counts)
        assertEquals(Tone.NEGATIVE, expected.overall)
    }

    @Test
    fun `an answer reports the summary when it names the overall tone and every count`() {
        val expected = summarize(DEMO_DOCUMENT)
        assertTrue(reports(DEMO_ANSWER, expected))
        assertTrue(reports("Negative overall. Positive: 5, negative: 7, neutral: 3.", expected))
        assertFalse(reports("Overall the review is positive: 5 positive, 7 negative and 3 neutral.", expected))
        assertFalse(reports("Overall the review is negative: 6 positive, 7 negative and 2 neutral.", expected))
    }

    @Test
    fun `Main's run logs every call, including the program's`() =
        runTest {
            val log = mutableListOf<String>()

            val answer =
                analyseLogging(fanOutExecutor(DEMO_DOCUMENT, DEMO_ANSWER), DEMO_DOCUMENT, ToneMode.CODE_MODE) { line ->
                    log += line
                }

            assertEquals(DEMO_ANSWER, answer)
            assertEquals("> $DEMO_DOCUMENT", log.first())
            assertEquals(1, log.count { it.startsWith("Tool called: ${CodeModeTool.DEFAULT_NAME},") })
            assertEquals(45, log.count { it.startsWith("Tool called: ") && CodeModeTool.DEFAULT_NAME !in it })
            assertEquals("Final result: $DEMO_ANSWER", log.last())
        }

    @Test
    fun `Compare's run measures both modes`() =
        runTest {
            val codeMode = measuredRun(fanOutExecutor(DEMO_DOCUMENT, DEMO_ANSWER), DEMO_DOCUMENT, ToneMode.CODE_MODE)

            assertTrue(reports(codeMode.outcome.answer, summarize(DEMO_DOCUMENT)))
            assertEquals(2, codeMode.stats.llmCallCount)
            assertEquals(1, codeMode.stats.llmToolCallCount)
            assertEquals(1, codeMode.stats.programCount)
            assertEquals(45, codeMode.stats.leafToolRunCount)

            val tools = ToneTools().asTools()
            val sentence = sentencesOf(DEMO_DOCUMENT).first()
            val toolCalling =
                measuredRun(
                    getMockExecutor {
                        mockLLMToolCall(tools.map { it to argsOf(it, sentence) }) onRequestEquals DEMO_DOCUMENT
                        mockLLMAnswer(DEMO_ANSWER).asDefaultResponse
                    },
                    DEMO_DOCUMENT,
                    ToneMode.TOOL_CALLING,
                )

            assertEquals(2, toolCalling.stats.llmCallCount)
            assertEquals(3, toolCalling.stats.llmToolCallCount)
            assertEquals(0, toolCalling.stats.programCount)
            assertEquals(3, toolCalling.stats.leafToolRunCount)
        }

    private fun argsOf(
        tool: ToolFromCallable<*>,
        text: String,
    ): ToolFromCallable.Args =
        ToolFromCallable.Args(mapOf(tool.callable.parameters.single { it.kind == KParameter.Kind.VALUE } to text))
}
