package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.durable.SnapshotStoreContract
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The [SnapshotStoreContract], and puts racing from two nodes with pools of their own. */
class JdbcSnapshotStoreTest : SnapshotStoreContract(TestPostgres.threads) {
    override suspend fun newStore(): SnapshotStore = JdbcSnapshotStore(TestPostgres.shared, freshTables())

    @Test
    fun `concurrent puts from two nodes keep the snapshot with the most delivered results`() =
        runTest {
            val prefix = freshTables()
            TestPostgres.pool(size = 4).use { a ->
                TestPostgres.pool(size = 4).use { b ->
                    val nodes = listOf(JdbcSnapshotStore(a, prefix), JdbcSnapshotStore(b, prefix))

                    withContext(TestPostgres.threads) {
                        (0L..40L)
                            .shuffled()
                            .mapIndexed { i, delivered -> async { nodes[i % 2].put(snapshot(delivered)) } }
                            .awaitAll()
                    }

                    val latest = assertNotNull(nodes[0].latest("run", "build-1"))
                    assertEquals(40, latest.delivered)
                    assertContentEquals(snapshot(40).bytes, latest.bytes)
                }
            }
        }

    private fun snapshot(delivered: Long): ProgramSnapshot =
        ProgramSnapshot("run", "build-1", delivered, byteArrayOf(0, delivered.toByte(), -1))
}
