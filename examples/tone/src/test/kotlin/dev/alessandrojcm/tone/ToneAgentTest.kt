package dev.alessandrojcm.tone

import ai.koog.agents.core.tools.reflect.ToolFromCallable
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.serialization.JSONElement
import ai.koog.serialization.JSONObject
import ai.koog.serialization.JSONPrimitive
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.examples.support.OpenCodeGo
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.reflect.KParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Six sentences the fan-out analyses: three positive, two negative, one neutral. */
private val DOCUMENT: String =
    listOf(
        "I absolutely love this product, it is fantastic.",
        "The service was terrible and I am angry.",
        "It works as expected, nothing special.",
        "What a wonderful experience, I am delighted.",
        "This is the worst purchase I have ever made.",
        "The design is beautiful and I enjoy using it.",
    ).joinToString(" ")

/**
 * The fan-out: for every sentence, all three tone tools in parallel, then aggregate counts, the worst two, and tone.
 */
private val PROGRAM: String =
    """
    const sentences = [
      "I absolutely love this product, it is fantastic.",
      "The service was terrible and I am angry.",
      "It works as expected, nothing special.",
      "What a wonderful experience, I am delighted.",
      "This is the worst purchase I have ever made.",
      "The design is beautiful and I enjoy using it.",
    ];
    const analyses = await Promise.all(
      sentences.map(async (sentence) => {
        const [positive, negative, neutral] = await Promise.all([
          tools.positive_tone_analyzer({ text: sentence }),
          tools.negative_tone_analyzer({ text: sentence }),
          tools.neutral_tone_analyzer({ text: sentence }),
        ]);
        return { sentence, positive, negative, neutral };
      }),
    );
    const counts = { positive: 0, negative: 0, neutral: 0 };
    for (const a of analyses) {
      const scores = { positive: a.positive.score, negative: a.negative.score, neutral: a.neutral.score };
      const dominant =
        scores.positive >= scores.negative && scores.positive >= scores.neutral ? "positive"
          : scores.negative >= scores.neutral ? "negative"
          : "neutral";
      counts[dominant] += 1;
    }
    const mostNegative = analyses
      .map((a) => ({ sentence: a.sentence, score: a.negative.score }))
      .sort((a, b) => b.score - a.score)
      .slice(0, 2);
    const overall = counts.positive >= counts.negative && counts.positive >= counts.neutral
      ? "positive"
      : counts.negative >= counts.neutral ? "negative" : "neutral";
    return { counts, mostNegative, overall };
    """.trimIndent()

/** The expected tone-tool calls the program makes: each of the three tools, once per sentence, six times. */
private val EXPECTED_TOOL_RUNS: Map<String, Int> =
    mapOf(
        "positive_tone_analyzer" to 6,
        "negative_tone_analyzer" to 6,
        "neutral_tone_analyzer" to 6,
    )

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

    /** An LLM that answers [DOCUMENT] with [PROGRAM], then with text. */
    private fun codeModeExecutor(): PromptExecutor =
        getMockExecutor {
            mockLLMToolCall(toneCodeModeTool(), CodeModeTool.Args(PROGRAM)) onRequestEquals DOCUMENT
            mockLLMAnswer("Positive overall, three positive and two negative sentences.").asDefaultResponse
        }

    @Test
    fun `in code mode the LLM sees only run_code, and every fan-out call is a tool event with a call key`() =
        runTest {
            val toolsOffered = mutableListOf<List<String>>()
            val toolsStarted = ConcurrentLinkedQueue<String>()
            val resultsByName = ConcurrentLinkedQueue<Pair<String, JSONElement>>()
            val innerCallIds = ConcurrentLinkedQueue<String>()

            val result =
                toneAgent(codeModeExecutor(), OpenCodeGo.deepSeekV41Flash, mode = ToneMode.CODE_MODE) {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name } }
                        onToolCallStarting { event ->
                            toolsStarted += event.toolName
                            if (event.toolName != CodeModeTool.NAME) innerCallIds += checkNotNull(event.toolCallId)
                        }
                        onToolCallCompleted { event ->
                            resultsByName += event.toolName to checkNotNull(event.toolResult)
                        }
                    }
                }.use { it.run(DOCUMENT) }

            assertEquals("Positive overall, three positive and two negative sentences.", result)
            assertEquals(listOf(listOf(CodeModeTool.NAME), listOf(CodeModeTool.NAME)), toolsOffered)
            // run_code starts first; its program's calls follow, the 18 inner calls in any order.
            assertEquals(CodeModeTool.NAME, toolsStarted.first())
            assertEquals(EXPECTED_TOOL_RUNS, toolsStarted.drop(1).groupingBy { it }.eachCount())

            // Each inner call carries a call key `<runId>:<callId>` as its id, distinct from run_code's own id.
            assertEquals(18, innerCallIds.size)
            val runId = innerCallIds.map { it.substringBeforeLast(':') }.toSet()
            assertEquals(1, runId.size, "all inner calls share one program run id")
            assertTrue(innerCallIds.all { it.substringAfterLast(':').toIntOrNull() != null })

            // Structured results reach the events as JSON objects.
            val positive = resultsByName.first { it.first == "positive_tone_analyzer" }.second as JSONObject
            assertEquals(setOf("tone", "score", "matched", "evidence"), positive.entries.keys)

            // The program's completion value is the aggregation, as JSON, which run_code returns to the LLM.
            val runCodeResult = resultsByName.single { it.first == CodeModeTool.NAME }.second
            val programValue = (runCodeResult as JSONPrimitive).content
            val aggregated = Json.parseToJsonElement(programValue).jsonObject
            val counts = aggregated.getValue("counts").jsonObject
            assertEquals(3, counts.getValue("positive").jsonPrimitive.int)
            assertEquals(2, counts.getValue("negative").jsonPrimitive.int)
            assertEquals(1, counts.getValue("neutral").jsonPrimitive.int)
            assertEquals("positive", aggregated.getValue("overall").jsonPrimitive.content)
            assertEquals(2, aggregated.getValue("mostNegative").jsonArray.size)
        }

    @Test
    fun `tool calling runs the tone tools in parallel and finishes on the assistant's text answer`() =
        runTest {
            val executor =
                getMockExecutor {
                    mockLLMToolCall(
                        listOf(
                            call("positive_tone_analyzer", "I love it."),
                            call("negative_tone_analyzer", "I love it."),
                            call("neutral_tone_analyzer", "I love it."),
                            call("positive_tone_analyzer", "I hate it."),
                            call("negative_tone_analyzer", "I hate it."),
                            call("neutral_tone_analyzer", "I hate it."),
                        ),
                    ) onRequestEquals DOCUMENT
                    mockLLMAnswer("One positive sentence and one negative sentence.").asDefaultResponse
                }
            val toolResults = ConcurrentLinkedQueue<String>()

            val result =
                toneAgent(executor, OpenCodeGo.deepSeekV41Flash) {
                    handleEvents {
                        onToolCallCompleted { event -> toolResults += checkNotNull(event.toolResult).toString() }
                    }
                }.use { it.run(DOCUMENT) }

            assertEquals("One positive sentence and one negative sentence.", result)
            // The positive tool's result for "I love it." is structured JSON, not a sentence.
            assertTrue(toolResults.any { it.contains("\"tone\"") && it.contains("\"POSITIVE\"") }, "$toolResults")
        }
}
