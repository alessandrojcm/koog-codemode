package dev.alessandrojcm.codemode.durable

class InMemoryJournalStoreTest : JournalStoreContract() {
    override suspend fun newStore(): JournalStore = InMemoryJournalStore()
}
