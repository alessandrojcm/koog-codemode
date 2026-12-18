package dev.alessandrojcm.tone

import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import dev.alessandrojcm.codemode.CodeModeTool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * The program a model writes for the fan-out, over [sentences] embedded as a literal array, as a model must embed its
 * input: for every sentence all three tone tools at once, then the counts by `matched`, the [worst] most negative
 * sentences, and the overall tone.
 */
fun fanOutProgram(
    sentences: List<String>,
    worst: Int = 2,
): String {
    val literal = Json.encodeToString(JsonArray.serializer(), JsonArray(sentences.map(::JsonPrimitive)))
    return """
        const sentences = $literal;
        const analyses = await Promise.all(sentences.map(async (sentence) => {
          const [positive, negative, neutral] = await Promise.all([
            tools.positive_tone_analyzer({ text: sentence }),
            tools.negative_tone_analyzer({ text: sentence }),
            tools.neutral_tone_analyzer({ text: sentence }),
          ]);
          return { sentence, positive, negative, neutral };
        }));
        const counts = { positive: 0, negative: 0, neutral: 0 };
        for (const a of analyses) {
          const tone = [a.positive, a.negative, a.neutral].find((r) => r.matched).tone.toLowerCase();
          counts[tone] += 1;
        }
        const mostNegative = analyses
          .filter((a) => a.negative.matched)
          .sort((a, b) => b.negative.score - a.negative.score)
          .slice(0, $worst)
          .map((a) => ({ sentence: a.sentence, score: a.negative.score, evidence: a.negative.evidence }));
        const overall = Object.entries(counts).sort((a, b) => b[1] - a[1])[0][0];
        return { counts, mostNegative, overall };
        """.trimIndent()
}

/** A model that answers [document] with [fanOutProgram] over its sentences, then with [answer]. */
fun fanOutExecutor(
    document: String,
    answer: String,
): PromptExecutor =
    getMockExecutor {
        mockLLMToolCall(toneCodeModeTool(), CodeModeTool.Args(fanOutProgram(sentencesOf(document)))) onRequestEquals
            document
        mockLLMAnswer(answer).asDefaultResponse
    }
