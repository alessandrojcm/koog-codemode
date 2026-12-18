package dev.alessandrojcm.codemode.durable

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The [SnapshotStore] contract as tests. To check an adapter, extend this class in the adapter's tests and return a
 * store with no snapshots from [newStore], which each test calls once.
 *
 * ```kotlin
 * class S3SnapshotStoreTest : SnapshotStoreContract() {
 *     override suspend fun newStore(): SnapshotStore = S3SnapshotStore(client, freshBucket())
 * }
 * ```
 *
 * [concurrency] runs the tests that race writers against each other; it must be multithreaded.
 */
abstract class SnapshotStoreContract(
    private val concurrency: CoroutineDispatcher = Dispatchers.Default,
) {
    /** A store holding no snapshots. */
    abstract suspend fun newStore(): SnapshotStore

    /**
     * Whether [thread] is one the store's client needs for itself, such as its I/O event loop, which a caller with no
     * dispatcher of its own must never be resumed on. By default none is.
     */
    open fun isStoreThread(thread: Thread): Boolean = false

    private fun snapshot(
        delivered: Long,
        runId: String = "run-1",
        build: String = "build-a",
        bytes: ByteArray = "state $delivered".encodeToByteArray(),
    ): ProgramSnapshot = ProgramSnapshot(runId, build, delivered, bytes)

    private fun assertSame(
        expected: ProgramSnapshot,
        actual: ProgramSnapshot?,
    ) {
        assertNotNull(actual)
        assertEquals(expected.runId, actual.runId)
        assertEquals(expected.build, actual.build)
        assertEquals(expected.delivered, actual.delivered)
        assertContentEquals(expected.bytes, actual.bytes)
    }

    @Test
    fun `a run with no snapshot has no latest`() =
        runTest {
            assertNull(newStore().latest("run-1", "build-a"))
        }

    @Test
    fun `a snapshot reads back as it was put`() =
        runTest {
            val store = newStore()
            // Every byte value, and more than a small buffer holds.
            val bytes = ByteArray(300_000) { it.toByte() } + Random(7).nextBytes(1000)
            val snapshot = snapshot(4, bytes = bytes)

            store.put(snapshot)

            assertSame(snapshot, store.latest("run-1", "build-a"))
        }

    @Test
    fun `latest is the snapshot with the most delivered results, whatever order they were put in`() =
        runTest {
            val store = newStore()

            store.put(snapshot(4))
            store.put(snapshot(12))
            store.put(snapshot(8))

            assertSame(snapshot(12), store.latest("run-1", "build-a"))
        }

    @Test
    fun `a snapshot with as many delivered results as the stored one leaves the stored one in place`() =
        runTest {
            val store = newStore()
            val stored = snapshot(5)

            store.put(stored)
            store.put(snapshot(5, bytes = "another state".encodeToByteArray()))

            assertSame(stored, store.latest("run-1", "build-a"))
        }

    @Test
    fun `snapshots are kept per build`() =
        runTest {
            val store = newStore()

            store.put(snapshot(4, build = "build-a"))
            store.put(snapshot(9, build = "build-b"))

            assertSame(snapshot(4, build = "build-a"), store.latest("run-1", "build-a"))
            assertSame(snapshot(9, build = "build-b"), store.latest("run-1", "build-b"))
            assertNull(store.latest("run-1", "build-c"))
        }

    @Test
    fun `snapshots are kept per run`() =
        runTest {
            val store = newStore()

            store.put(snapshot(4, runId = "one"))
            store.put(snapshot(9, runId = "two"))

            assertSame(snapshot(4, runId = "one"), store.latest("one", "build-a"))
            assertSame(snapshot(9, runId = "two"), store.latest("two", "build-a"))
            assertNull(store.latest("three", "build-a"))
        }

    @Test
    fun `delete removes every build's snapshots of the run and no other run's`() =
        runTest {
            val store = newStore()
            store.put(snapshot(4, build = "build-a"))
            store.put(snapshot(5, build = "build-b"))
            store.put(snapshot(6, runId = "other"))

            store.delete("run-1")

            assertNull(store.latest("run-1", "build-a"))
            assertNull(store.latest("run-1", "build-b"))
            assertSame(snapshot(6, runId = "other"), store.latest("other", "build-a"))
        }

    @Test
    fun `deleting a run with no snapshots does nothing`() =
        runTest {
            val store = newStore()
            store.put(snapshot(6, runId = "other"))

            store.delete("run-1")

            assertSame(snapshot(6, runId = "other"), store.latest("other", "build-a"))
        }

    @Test
    fun `a run can take snapshots again after a delete`() =
        runTest {
            val store = newStore()
            store.put(snapshot(9))
            store.delete("run-1")

            store.put(snapshot(2))

            assertSame(snapshot(2), store.latest("run-1", "build-a"))
        }

    @Test
    fun `a snapshot of the library's build reads back under that build`() =
        runTest {
            val store = newStore()
            val build = ProgramSnapshot.currentBuild

            store.put(snapshot(3, build = build))

            assertSame(snapshot(3, build = build), store.latest("run-1", build))
            assertNull(store.latest("run-1", "$build-other"))
        }

    @Test
    fun `a caller with no dispatcher of its own never resumes on the store's own threads`() =
        runTest {
            val store = newStore()

            val threads =
                withoutDispatcher {
                    buildList {
                        store.put(snapshot(1))
                        add(Thread.currentThread())
                        val _ = store.latest("run-1", "build-a")
                        add(Thread.currentThread())
                        store.delete("run-1")
                        add(Thread.currentThread())
                    }
                }

            assertTrue(threads.none(::isStoreThread), "resumed on ${threads.map { it.name }}")
        }

    @Test
    fun `racing puts leave the snapshot with the most delivered results`() =
        runTest {
            val store = newStore()

            withContext(concurrency) {
                (1L..32L).shuffled(Random(3)).map { delivered -> async { store.put(snapshot(delivered)) } }.awaitAll()
            }

            assertSame(snapshot(32), store.latest("run-1", "build-a"))
        }
}
