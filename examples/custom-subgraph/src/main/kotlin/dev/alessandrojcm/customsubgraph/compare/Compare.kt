package dev.alessandrojcm.customsubgraph.compare

import dev.alessandrojcm.customsubgraph.DEFAULT_TOPIC
import dev.alessandrojcm.customsubgraph.RESEARCHED_FACTS
import dev.alessandrojcm.customsubgraph.ResearchMode
import dev.alessandrojcm.customsubgraph.measuredRun
import dev.alessandrojcm.examples.support.Comparison

/**
 * Researches [DEFAULT_TOPIC] and writes its summary `args[0]` times (default once) in each [ResearchMode], or only in
 * the modes named by the remaining arguments, one run at a time.
 */
suspend fun main(args: Array<String>) {
    val facts = RESEARCHED_FACTS.joinToString("; ") { it.joinToString(" or ") }
    val task = "Research and summarise: $DEFAULT_TOPIC\n\nCorrect: the summary mentions $facts"
    Comparison(ResearchMode.entries).run(args, task, ::println) { executor, llm, mode ->
        measuredRun(executor, DEFAULT_TOPIC, mode, llm)
    }
}
