package dev.alessandrojcm.tone

import ai.koog.agents.core.tools.reflect.ToolFromCallable
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.JSONElement
import ai.koog.serialization.JSONObject
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeLimits
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.ProgramResult
import dev.alessandrojcm.codemode.decodeValue
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** Six sentences: three positive, two negative, one neutral. */
private val DOCUMENT: String =
    listOf(
        "I absolutely love this product, it is fantastic.",
        "The service was terrible and I am angry.",
        "It works as expected, nothing special.",
        "What a wonderful experience, I am delighted.",
        "This is the worst purchase I have ever made.",
        "The design is beautiful and I enjoy using it.",
    ).joinToString(" ")

private const val ANSWER = "Positive overall: 3 positive, 2 negative and 1 neutral sentence."

private val TONE_TOOLS = listOf("negative_tone_analyzer", "neutral_tone_analyzer", "positive_tone_analyzer")

/** The program's completion value, from `run_code`'s result as Koog's events carry it. */
private fun programValue(runCodeResult: JSONElement): JsonObject =
    ProgramResult.of(runCodeResult).decodeValue<JsonObject>()

private fun JsonObject.count(tone: Tone): Int =
    getValue("counts")
        .jsonObject
        .getValue(tone.name.lowercase())
        .jsonPrimitive.int

class ToneAgentTest {
    private val toolsByName = ToneTools().asTools().associateBy { it.name }

    /** Builds the (tool, args) pair the mock LLM emits as a tool call for a one-argument tone tool. */
    private fun call(
        name: String,
        text: String,
    ): Pair<ToolFromCallable<*>, ToolFromCallable.Args> {
        val tool = toolsByName.getValue(name)
        val parameter = tool.callable.parameters.single { it.kind == KParameter.Kind.VALUE }
        return tool to ToolFromCallable.Args(mapOf(parameter to text))
    }

    @Test
    fun `in code mode the LLM sees only run_code, and every fan-out call is a tool event`() =
        runTest {
            val toolsOffered = mutableListOf<List<String>>()
            val toolsStarted = ConcurrentLinkedQueue<String>()
            val results = ConcurrentLinkedQueue<Pair<String, JSONElement>>()
            val innerCallIds = ConcurrentLinkedQueue<String>()

            val result =
                toneAgent(fanOutExecutor(DOCUMENT, ANSWER), mode = ToneMode.CODE_MODE) {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name } }
                        onToolCallStarting { event ->
                            toolsStarted += event.toolName
                            if (event.toolName !=
                                CodeModeTool.DEFAULT_NAME
                            ) {
                                innerCallIds += checkNotNull(event.toolCallId)
                            }
                        }
                        onToolCallCompleted { event -> results += event.toolName to checkNotNull(event.toolResult) }
                    }
                }.use { it.run(DOCUMENT) }

            assertEquals(ANSWER, result)
            assertEquals(listOf(listOf(CodeModeTool.DEFAULT_NAME), listOf(CodeModeTool.DEFAULT_NAME)), toolsOffered)
            // run_code starts first; its program's 18 calls follow in any order.
            assertEquals(CodeModeTool.DEFAULT_NAME, toolsStarted.first())
            assertEquals(TONE_TOOLS.associateWith { 6 }, toolsStarted.drop(1).groupingBy { it }.eachCount())

            // Each inner call's id is its call key, `<runId>:<generation>:<callIndex>`: one program run, calls numbered
            // from 0.
            assertEquals(1, innerCallIds.map { it.substringBeforeLast(':') }.toSet().size)
            assertEquals((0..17).toSet(), innerCallIds.map { it.substringAfterLast(':').toInt() }.toSet())

            // A tool's structured result reaches the events as a JSON object.
            val positive = results.first { it.first == "positive_tone_analyzer" }.second as JSONObject
            assertEquals(setOf("tone", "score", "matched", "evidence"), positive.entries.keys)

            // run_code's result holds the program's completion value as JSON, the same aggregation Kotlin computes.
            val aggregated = programValue(results.single { it.first == CodeModeTool.DEFAULT_NAME }.second)
            val expected = summarize(DOCUMENT)
            Tone.entries.forEach { tone -> assertEquals(expected.counts[tone] ?: 0, aggregated.count(tone), "$tone") }
            assertEquals(mapOf(Tone.POSITIVE to 3, Tone.NEGATIVE to 2, Tone.NEUTRAL to 1), expected.counts)
            assertEquals("positive", aggregated.getValue("overall").jsonPrimitive.content)
            assertEquals(2, aggregated.getValue("mostNegative").jsonArray.size)
        }

    /** What the fan-out of a 50-sentence document, 150 calls under `Promise.all`, did. */
    private class FanOut(
        val leafStarts: Int,
        val maxInFlight: Int,
        val runCodeResult: JSONElement,
        val document: String,
    )

    /** Runs the fan-out with its programs bounded by [limits]. */
    private suspend fun fanOut(limits: CodeModeLimits = CodeModeLimits()): FanOut {
        val templates = sentencesOf(DEMO_DOCUMENT)
        val document = List(50) { index -> templates[index % templates.size] }.joinToString(" ")
        val leafStarts = AtomicInteger()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        val runCodeResult = ConcurrentLinkedQueue<JSONElement>()

        val _ =
            toneCodeModeAgent(
                fanOutExecutor(document, ANSWER),
                // Each call waits, as the notebook's tools wait for their LLM, so overlapping calls show.
                toneTools = ToneTools(latency = 50.milliseconds),
                limits = limits,
            ) {
                handleEvents {
                    onToolCallStarting { event ->
                        if (event.toolName != CodeModeTool.DEFAULT_NAME) {
                            leafStarts.incrementAndGet()
                            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                        }
                    }
                    onToolCallCompleted { event ->
                        if (event.toolName == CodeModeTool.DEFAULT_NAME) {
                            runCodeResult += checkNotNull(event.toolResult)
                        } else {
                            inFlight.decrementAndGet()
                        }
                    }
                }
            }.use { it.run(document) }
        return FanOut(leafStarts.get(), maxInFlight.get(), runCodeResult.single(), document)
    }

    private fun FanOut.assertSummarized() {
        val aggregated = programValue(runCodeResult)
        val expected = summarize(document)
        Tone.entries.forEach { tone -> assertEquals(expected.counts[tone] ?: 0, aggregated.count(tone), "$tone") }
    }

    @Test
    fun `a 50-sentence document fans out to 150 calls that overlap, each a tool event`() =
        runTest {
            val fanOut = fanOut()

            assertEquals(150, fanOut.leafStarts)
            assertEquals(150, fanOut.maxInFlight, "Promise.all has every call in flight at once")
            fanOut.assertSummarized()
        }

    @Test
    fun `with maxConcurrentToolCalls the fan-out never has more calls in flight than that`() =
        runTest {
            val fanOut = fanOut(CodeModeLimits(timeout = null, maxConcurrentToolCalls = 10))

            assertEquals(150, fanOut.leafStarts)
            assertEquals(10, fanOut.maxInFlight, "the calls past 10 wait for a running one to finish")
            fanOut.assertSummarized()
        }

    @Test
    fun `run_code describes the tools' arguments and results as signatures`() {
        val description = toneCodeModeTool().descriptor.description
        // The result type comes from ToneAnalysis' serializer; the descriptions only say what its fields mean.
        assertTrue(
            """- tools.positive_tone_analyzer({ text: string }): Promise<{ tone: "POSITIVE" | "NEGATIVE" | """ +
                """"NEUTRAL", score: number, matched: boolean, evidence: Array<string> }> // Analyses whether""" in
                description,
            description,
        )
        assertFalse("Returns {" in description, description)
        // The document's sentences reach the program as an input, which the LLM reads instead of copying.
        assertTrue(
            "- inputs.sentences: Array<string> // The document's sentences, in order." in description,
            description,
        )
    }

    @Test
    fun `what the LLM reads back from run_code`() =
        runTest {
            suspend fun readBack(program: String): MessagePart.Tool.Result {
                val sent = ConcurrentLinkedQueue<MessagePart.Tool.Result>()
                val executor: PromptExecutor =
                    getMockExecutor {
                        mockLLMProgram(program) onRequestEquals DOCUMENT
                        mockLLMAnswer(ANSWER).asDefaultResponse
                    }
                val _ =
                    toneAgent(executor, mode = ToneMode.CODE_MODE) {
                        handleEvents {
                            onLLMCallStarting { event ->
                                sent +=
                                    event.prompt.messages
                                        .flatMap { it.parts }
                                        .filterIsInstance<MessagePart.Tool.Result>()
                            }
                        }
                    }.use { it.run(DOCUMENT) }
                return sent.single()
            }

            // A failed program's text, without Koog's wrapping of a failed tool's message.
            fun MessagePart.Tool.Result.text(): String =
                parts
                    .filterIsInstance<MessagePart.Text>()
                    .joinToString("") { it.text }
                    .removePrefix("Tool with name '${CodeModeTool.DEFAULT_NAME}' failed to execute due to the error: ")
                    .removeSuffix("\n!")

            // Logs follow the value, so the result as a whole is no longer JSON.
            val logged = readBack("console.log('checked', 3); return { n: 3 }")
            assertEquals(
                """
                {"n":3}

                console output:
                checked 3
                """.trimIndent(),
                logged.text(),
            )
            assertFalse(logged.isError)

            // A call with arguments that don't match the signature throws in the program; uncaught, it ends the run
            // with what doesn't match, in the signature's terms, and a location in the program. The program failed, so
            // the LLM gets an error result.
            val failed = readBack("return Promise.all([tools.positive_tone_analyzer({ txt: 'I love it' })])")
            assertTrue(
                failed.text().startsWith(
                    "ExecutionFailure: Error: tools.positive_tone_analyzer({ text: string }) was called with " +
                        """arguments that don't match its signature: "text" is missing (string); """ +
                        """"txt" is not an argument.""" +
                        "\n    at <program>:1:",
                ),
                failed.text(),
            )
            assertFalse("kotlin" in failed.text(), failed.text())
            assertTrue(failed.isError)

            val syntax = readBack("return [1, 2")
            assertTrue(syntax.text().startsWith("ParseError: SyntaxError: Unexpected end of input."), syntax.text())
            assertTrue(syntax.isError)
        }

    @Test
    fun `tool calling runs the tone tools in parallel and finishes on the assistant's text answer`() =
        runTest {
            val executor =
                getMockExecutor {
                    mockLLMToolCall(
                        listOf("I love it.", "I hate it.").flatMap { sentence ->
                            TONE_TOOLS.map { tool -> call(tool, sentence) }
                        },
                    ) onRequestEquals DOCUMENT
                    mockLLMAnswer("One positive sentence and one negative sentence.").asDefaultResponse
                }
            val toolResults = ConcurrentLinkedQueue<String>()

            val result =
                toneAgent(executor) {
                    handleEvents {
                        onToolCallCompleted { event -> toolResults += checkNotNull(event.toolResult).toString() }
                    }
                }.use { it.run(DOCUMENT) }

            assertEquals("One positive sentence and one negative sentence.", result)
            assertEquals(6, toolResults.size)
            // The positive tool's result for "I love it." is structured JSON, not a sentence.
            assertTrue(toolResults.any { """"tone":"POSITIVE"""" in it && """"matched":true""" in it }, "$toolResults")
        }
}
