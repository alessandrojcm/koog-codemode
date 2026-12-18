package dev.alessandrojcm.codemode.tear.journal

import dev.tear.host.serveTests

/**
 * Serves the JournalStore model test on the channel tear gave this process: against the store named by the first
 * argument (`in-memory` by default), running each round's actions as the second argument's mode says: `serial` (the default),
 * `parallel` or `gated` (see [JournalNodes.Mode]).
 */
fun main(args: Array<String>) {
    val name = args.getOrElse(1) { "serial" }
    val mode =
        JournalNodes.Mode.entries.firstOrNull { it.name.lowercase() == name }
            ?: error("Unknown mode '$name': ${JournalNodes.Mode.entries.map { it.name.lowercase() }}")
    journalStoreFactory(args.firstOrNull() ?: "in-memory").use { factory ->
        serveTests(JournalStoreTest(factory, mode))
    }
}
