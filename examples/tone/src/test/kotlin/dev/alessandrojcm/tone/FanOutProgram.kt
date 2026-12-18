package dev.alessandrojcm.tone

import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import dev.alessandrojcm.codemode.testing.mockLLMProgram

/**
 * The program a model writes for the fan-out, over the sentences in its inputs, which the model needn't copy into it:
 * for every sentence all three tone tools at once, then the counts by `matched`, the [worst] most negative sentences,
 * and the overall tone.
 */
fun fanOutProgram(worst: Int = 2): String =
    """
    const sentences = inputs.$SENTENCES_INPUT;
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

/** A model that answers [document] with [fanOutProgram], which reads its sentences, then with [answer]. */
fun fanOutExecutor(
    document: String,
    answer: String,
): PromptExecutor =
    getMockExecutor {
        mockLLMProgram(fanOutProgram()) onRequestEquals
            document
        mockLLMAnswer(answer).asDefaultResponse
    }
