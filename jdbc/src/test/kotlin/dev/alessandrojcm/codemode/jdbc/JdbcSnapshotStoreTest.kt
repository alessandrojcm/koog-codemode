package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class JdbcSnapshotStoreTest {
    private suspend fun newStore(): JdbcSnapshotStore = JdbcSnapshotStore(TestPostgres.shared, freshTables())

    private fun snapshot(
        delivered: Long,
        runId: String = "run",
        build: String = "build-1",
    ): ProgramSnapshot = ProgramSnapshot(runId, build, delivered, byteArrayOf(0, delivered.toByte(), -1))

    private fun assertSnapshot(
        expected: ProgramSnapshot,
        actual: ProgramSnapshot?,
    ) {
        assertNotNull(actual)
        assertEquals(
            listOf(expected.runId, expected.build, expected.delivered),
            listOf(actual.runId, actual.build, actual.delivered),
        )
        assertContentEquals(expected.bytes, actual.bytes)
    }

    @Test
    fun `a run with no snapshot has no latest`() =
        runTest {
            assertNull(newStore().latest("run", "build-1"))
        }

    @Test
    fun `a snapshot round-trips`() =
        runTest {
            val store = newStore()
            val bytes = ByteArray(256 * 1024) { it.toByte() }
            val snapshot = ProgramSnapshot("run", "build-1", 3, bytes)

            store.put(snapshot)

            assertSnapshot(snapshot, store.latest("run", "build-1"))
        }

    @Test
    fun `the snapshot with the most delivered results is kept`() =
        runTest {
            val store = newStore()

            store.put(snapshot(2))
            store.put(snapshot(5))
            store.put(snapshot(4))

            assertSnapshot(snapshot(5), store.latest("run", "build-1"))
        }

    @Test
    fun `a snapshot with as many delivered results keeps the stored one`() =
        runTest {
            val store = newStore()
            val stored = snapshot(5)

            store.put(stored)
            store.put(ProgramSnapshot("run", "build-1", 5, byteArrayOf(9)))

            assertSnapshot(stored, store.latest("run", "build-1"))
        }

    @Test
    fun `builds and runs are kept apart`() =
        runTest {
            val store = newStore()

            store.put(snapshot(5, build = "build-1"))
            store.put(snapshot(2, build = "build-2"))
            store.put(snapshot(7, runId = "other"))

            assertSnapshot(snapshot(5, build = "build-1"), store.latest("run", "build-1"))
            assertSnapshot(snapshot(2, build = "build-2"), store.latest("run", "build-2"))
            assertNull(store.latest("run", "build-3"))
        }

    @Test
    fun `delete removes every build of a run and nothing else`() =
        runTest {
            val store = newStore()
            store.put(snapshot(5, build = "build-1"))
            store.put(snapshot(2, build = "build-2"))
            store.put(snapshot(7, runId = "other"))

            store.delete("run")
            store.delete("never-stored")

            assertNull(store.latest("run", "build-1"))
            assertNull(store.latest("run", "build-2"))
            assertSnapshot(snapshot(7, runId = "other"), store.latest("other", "build-1"))
        }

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

                    assertSnapshot(snapshot(40), nodes[0].latest("run", "build-1"))
                }
            }
        }
}
