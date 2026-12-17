package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.JournalStoreContract

class JdbcJournalStoreContractTest : JournalStoreContract() {
    override suspend fun newStore(): JournalStore = JdbcJournalStore(TestPostgres.shared, freshTables())
}
