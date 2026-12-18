package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.JournalStoreContract
import dev.alessandrojcm.codemode.durable.JournalStoreNodesContract

class JdbcJournalStoreContractTest : JournalStoreContract() {
    override suspend fun newStore(): JournalStore = JdbcJournalStore(TestPostgres.shared, freshTables())
}

/** Two nodes on one database, each with a connection pool of its own. */
class JdbcJournalStoreNodesTest : JournalStoreNodesContract(TestPostgres.threads) {
    override suspend fun newNodes(): Pair<JournalStore, JournalStore> {
        val prefix = freshTables()
        val (a, b) = TestPostgres.nodes
        return JdbcJournalStore(a, prefix) to JdbcJournalStore(b, prefix)
    }
}
