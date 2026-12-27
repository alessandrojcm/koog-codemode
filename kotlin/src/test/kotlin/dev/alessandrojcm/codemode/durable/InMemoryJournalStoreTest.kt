package dev.alessandrojcm.codemode.durable

class InMemoryJournalStoreTest : JournalStoreContract() {
    override suspend fun newStore(): JournalStore = InMemoryJournalStore()
}

/** Nodes of one process share one in-memory store. */
class InMemoryJournalStoreNodesTest : JournalStoreNodesContract() {
    override suspend fun newNodes(): Pair<JournalStore, JournalStore> = InMemoryJournalStore().let { it to it }
}
