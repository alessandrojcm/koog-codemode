package dev.alessandrojcm.codemode.tear.journal

import dev.tear.host.serveTests

/**
 * Serves the JournalStore model test on the channel tear gave this process: against the store named by the first
 * argument (`in-memory` by default), running each round's actions one after another (`serial`, the default) or at once
 * (`parallel`) as the second.
 */
fun main(args: Array<String>) {
    val parallel =
        when (val mode = args.getOrElse(1) { "serial" }) {
            "serial" -> false
            "parallel" -> true
            else -> error("Unknown mode '$mode': serial or parallel")
        }
    journalStoreFactory(args.firstOrNull() ?: "in-memory").use { factory ->
        serveTests(JournalStoreTest(factory, parallel))
    }
}
