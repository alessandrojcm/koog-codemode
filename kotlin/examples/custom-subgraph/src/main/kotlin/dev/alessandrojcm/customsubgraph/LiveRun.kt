package dev.alessandrojcm.customsubgraph

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.GoModel
import dev.alessandrojcm.examples.support.MeasuredRun
import dev.alessandrojcm.examples.support.Outcome
import dev.alessandrojcm.examples.support.measureRun

/** Koog's example's default topic, which the canned search results cover. */
const val DEFAULT_TOPIC: String = "the history of artificial intelligence"

/**
 * Facts from the canned search results on [DEFAULT_TOPIC] that a researched summary states, each as the words, any of
 * which states it: the field's founding, its winters, and its deep learning era.
 */
val RESEARCHED_FACTS: List<List<String>> =
    listOf(
        listOf("dartmouth", "1956"),
        listOf("winter"),
        listOf("deep learning", "transformer", "alexnet"),
    )

/**
 * Whether [summary] uses the research on [DEFAULT_TOPIC]: it states each of [RESEARCHED_FACTS], in any words. Loose on
 * purpose, as the plan and write steps reword the findings freely; a summary that drops the research fails it.
 */
fun usesResearch(summary: String): Boolean {
    val text = summary.lowercase()
    return RESEARCHED_FACTS.all { fact -> fact.any { it in text } }
}

/**
 * Researches [topic] in [mode] on [executor] with [llm] and measures the run; it is correct when its summary
 * [usesResearch]. `Compare`'s run.
 */
suspend fun measuredRun(
    executor: PromptExecutor,
    topic: String,
    mode: ResearchMode,
    llm: GoModel,
): MeasuredRun =
    measureRun { stats ->
        researchAssistant(executor, llm, mode) {
            handleEvents { stats.record(this) }
        }.use { agent ->
            val summary = agent.run(topic)
            Outcome(summary, usesResearch(summary))
        }
    }
