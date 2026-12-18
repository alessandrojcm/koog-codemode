package dev.alessandrojcm.tone

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlin.time.Duration

/** The three tones the agent classifies a sentence into. */
enum class Tone {
    POSITIVE,
    NEGATIVE,
    NEUTRAL,
}

/**
 * What one tone tool reports for one sentence: the [tone] it tested, how strongly it is present ([score], in
 * `0.0..1.0`), whether it is the sentence's dominant tone ([matched]), and the words that signalled it ([evidence]).
 *
 * This is the structured result a code-mode program receives: psychoscript hands the program this object, so a
 * program reads `result.score` and `result.matched` like any other object. It is `@Serializable` because Koog
 * serializes a tool's result to JSON before the program sees it.
 */
@Serializable
data class ToneAnalysis(
    val tone: Tone,
    val score: Double,
    val matched: Boolean,
    val evidence: List<String>,
)

/**
 * What each tool's description says about its result. Code mode shows the LLM a tool's arguments as a TypeScript-like
 * signature, but not its result type, so the result's shape has to be spelled out here by hand.
 */
private const val RESULT_SHAPE =
    """Returns { tone: "POSITIVE" | "NEGATIVE" | "NEUTRAL", score: number, matched: boolean, """ +
        "evidence: string[] }: score is how strongly the tone is present, from 0 to 1; matched is true for exactly " +
        "one of the three tools, the sentence's dominant tone; evidence lists the words that signalled it."

/**
 * A deterministic, lexicon-based tone analyzer, standing in for the notebook's tools, which each call an LLM. It needs
 * no network, so the fan-out runs in tests and on a shared budget. The three tools mirror the notebook's
 * `positive_tone_analyzer`, `negative_tone_analyzer` and `neutral_tone_analyzer`, but return a [ToneAnalysis] instead
 * of a sentence. Each call waits [latency] first, to stand in for the notebook's LLM round trip.
 */
@LLMDescription("Tools for analysing the tone of a sentence of text")
class ToneTools(
    private val latency: Duration = Duration.ZERO,
) : ToolSet {
    /** Waits [latency], as the notebook's tools wait for their LLM, then analyses. */
    private suspend fun analyzeAfterLatency(
        text: String,
        tone: Tone,
    ): ToneAnalysis {
        delay(latency)
        return analyze(text, tone)
    }

    @LLMDescription("Analyses whether the given text has a positive tone. $RESULT_SHAPE")
    @Tool(customName = "positive_tone_analyzer")
    suspend fun positiveToneAnalyzer(
        @LLMDescription("The text to analyse for a positive tone.") text: String,
    ): ToneAnalysis = analyzeAfterLatency(text, Tone.POSITIVE)

    @LLMDescription("Analyses whether the given text has a negative tone. $RESULT_SHAPE")
    @Tool(customName = "negative_tone_analyzer")
    suspend fun negativeToneAnalyzer(
        @LLMDescription("The text to analyse for a negative tone.") text: String,
    ): ToneAnalysis = analyzeAfterLatency(text, Tone.NEGATIVE)

    @LLMDescription("Analyses whether the given text has a neutral tone. $RESULT_SHAPE")
    @Tool(customName = "neutral_tone_analyzer")
    suspend fun neutralToneAnalyzer(
        @LLMDescription("The text to analyse for a neutral tone.") text: String,
    ): ToneAnalysis = analyzeAfterLatency(text, Tone.NEUTRAL)
}

private val TOKEN_REGEX = Regex("""\W+""")

private val POSITIVE_WORDS =
    setOf(
        "great",
        "good",
        "excellent",
        "love",
        "loved",
        "wonderful",
        "happy",
        "amazing",
        "fantastic",
        "beautiful",
        "delighted",
        "pleased",
        "thrilled",
        "enjoy",
        "enjoyed",
        "brilliant",
        "superb",
        "outstanding",
        "perfect",
        "perfectly",
        "awesome",
        "glad",
        "nice",
        "terrific",
        "joy",
        "excited",
    )

private val NEGATIVE_WORDS =
    setOf(
        "bad",
        "terrible",
        "awful",
        "horrible",
        "hate",
        "hated",
        "dreadful",
        "miserable",
        "sad",
        "angry",
        "upset",
        "disappointed",
        "failed",
        "failure",
        "broke",
        "broken",
        "worse",
        "worst",
        "poor",
        "regret",
        "worry",
        "worried",
        "fear",
        "afraid",
        "annoying",
        "disgusting",
        "damaged",
        "confusing",
        "poorly",
        "unhelpful",
        "rude",
        "disappointing",
        "frustrated",
        "sluggish",
        "freezes",
    )

/**
 * Scores [text] for [tone]. The positive and negative scores are each tone's share of the sentiment words, and the
 * neutral score is the share of non-sentiment words. `matched` is true for exactly one of the three tones, the
 * sentence's dominant one: positive or negative when it has more of that tone's words, neutral on a tie, including
 * no sentiment words at all.
 */
internal fun analyze(
    text: String,
    tone: Tone,
): ToneAnalysis {
    val words = text.lowercase().split(TOKEN_REGEX).filter(String::isNotBlank)
    val positive = words.filter(POSITIVE_WORDS::contains)
    val negative = words.filter(NEGATIVE_WORDS::contains)
    val sentimentCount = positive.size + negative.size
    return when (tone) {
        Tone.POSITIVE -> {
            ToneAnalysis(
                tone = Tone.POSITIVE,
                score = positive.size.toDouble() / sentimentCount.coerceAtLeast(MIN_SIGNAL),
                matched = positive.size > negative.size,
                evidence = positive.distinct(),
            )
        }

        Tone.NEGATIVE -> {
            ToneAnalysis(
                tone = Tone.NEGATIVE,
                score = negative.size.toDouble() / sentimentCount.coerceAtLeast(MIN_SIGNAL),
                matched = negative.size > positive.size,
                evidence = negative.distinct(),
            )
        }

        Tone.NEUTRAL -> {
            ToneAnalysis(
                tone = Tone.NEUTRAL,
                score = (words.size - sentimentCount).toDouble() / words.size.coerceAtLeast(MIN_SIGNAL),
                matched = positive.size == negative.size,
                evidence = emptyList(),
            )
        }
    }
}

/** Denominator floor for a score, so a text with no sentiment words scores 0.0 instead of dividing by zero. */
private const val MIN_SIGNAL = 1
