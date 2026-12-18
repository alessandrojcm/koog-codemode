package dev.alessandrojcm.tone

private val SENTENCE_END = Regex("""(?<=[.!?])\s+""")

/** [document]'s sentences, split after each `.`, `!` or `?`. */
fun sentencesOf(document: String): List<String> =
    document.split(SENTENCE_END).map(String::trim).filter(String::isNotBlank)

/**
 * The analysis an agent should reach for a document, computed in Kotlin from the same tools: how many sentences have
 * each tone as their dominant one, and the [overall] tone, the most common one.
 */
data class ToneSummary(
    val counts: Map<Tone, Int>,
) {
    /** The most common tone; a tie goes to the tone declared first in [Tone]. */
    val overall: Tone get() = Tone.entries.maxBy { tone -> counts[tone] ?: 0 }
}

/** [document]'s [ToneSummary]: each sentence counts towards the one tone whose tool matches it. */
fun summarize(document: String): ToneSummary =
    ToneSummary(
        sentencesOf(document)
            .map { sentence -> Tone.entries.single { tone -> analyze(sentence, tone).matched } }
            .groupingBy { it }
            .eachCount(),
    )
