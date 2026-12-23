package dev.alessandrojcm.tone.compare

import dev.alessandrojcm.examples.support.Comparison
import dev.alessandrojcm.tone.DEMO_DOCUMENT
import dev.alessandrojcm.tone.ToneMode
import dev.alessandrojcm.tone.measuredRun
import dev.alessandrojcm.tone.summarize

/**
 * Analyses [DEMO_DOCUMENT] `args[0]` times (default once) in each [ToneMode], or only in the modes named by the
 * remaining arguments, one run at a time.
 */
suspend fun main(args: Array<String>) {
    val expected = summarize(DEMO_DOCUMENT)
    val task = "$DEMO_DOCUMENT\n\nExpected: ${expected.counts}, overall ${expected.overall}"
    Comparison(ToneMode.entries).run(args, task, ::println) { executor, llm, mode ->
        measuredRun(executor, DEMO_DOCUMENT, mode, llm)
    }
}
