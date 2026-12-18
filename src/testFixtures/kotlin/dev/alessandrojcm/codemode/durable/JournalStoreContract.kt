package dev.alessandrojcm.codemode.durable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The [JournalStore] contract as tests. To check an adapter, extend this class in the adapter's tests and return a
 * store with no journals from [newStore], which each test calls once.
 *
 * ```kotlin
 * class DynamoJournalStoreTest : JournalStoreContract() {
 *     override suspend fun newStore(): JournalStore = DynamoJournalStore(client, freshTable())
 * }
 * ```
 *
 * [concurrency] runs the tests that race owners against each other; it must be multithreaded. For races between
 * stores on one backend, as between nodes, extend [JournalStoreNodesContract] too.
 */
abstract class JournalStoreContract(
    private val concurrency: CoroutineDispatcher = Dispatchers.Default,
) {
    /** A store holding no journals. */
    abstract suspend fun newStore(): JournalStore

    /**
     * Whether [thread] is one the store's client needs for itself, such as its I/O event loop, which a caller with no
     * dispatcher of its own must never be resumed on. By default none is.
     */
    open fun isStoreThread(thread: Thread): Boolean = false

    /** Asserts that [block] throws an [IllegalStateException] that is not a [FencedOutException]. */
    private inline fun assertIllegalState(block: () -> Unit) {
        val failure = assertFailsWith<IllegalStateException>(block = block)
        assertFalse(failure is FencedOutException, "expected an IllegalStateException, not $failure")
    }

    /** The [IllegalStateException] [block] threw, or `null` if it returned. */
    private suspend fun illegalStateOf(block: suspend () -> Any?): IllegalStateException? =
        try {
            val _ = block()
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (refused: IllegalStateException) {
            refused
        }

    private fun header(runId: String = "run-1"): JournalHeader =
        JournalHeader(runId, "hash", 42, 1_700_000_000_000, codeModeTool = "run_code")

    private fun record(
        seq: Long,
        callId: Long = seq,
    ): JournalRecord = JournalRecord(callId, seq, "plus", """{"a":$seq,"b":1}""", CallResult.Success("${seq + 1}"))

    @Test
    fun `the first acquire creates the journal at epoch 1`() =
        runTest {
            val store = newStore()

            val journal = store.acquire(header(), epoch = null)

            assertEquals(Journal(header(), epoch = 1, records = emptyList(), output = null), journal)
            assertEquals(journal, store.read("run-1"))
        }

    @Test
    fun `a header without a code-mode tool keeps none`() =
        runTest {
            val store = newStore()
            val header = header().copy(codeModeTool = null)

            val journal = store.acquire(header, epoch = null)

            assertEquals(header, journal.header)
            assertEquals(header, store.read("run-1")?.header)
        }

    @Test
    fun `a run never acquired reads as null`() =
        runTest {
            assertNull(newStore().read("missing"))
        }

    @Test
    fun `acquiring again raises the epoch and keeps the header and records`() =
        runTest {
            val store = newStore()
            val first = store.acquire(header(), epoch = null)
            store.append("run-1", first.epoch, record(0))

            val second =
                store.acquire(header().copy(seed = 7, programHash = "other", codeModeTool = "other"), epoch = null)

            assertEquals(Journal(header(), epoch = 2, records = listOf(record(0)), output = null), second)
        }

    @Test
    fun `an explicit epoch must be greater than the current one`() =
        runTest {
            val store = newStore()
            val _ = store.acquire(header(), epoch = 3)

            val _ = assertFailsWith<FencedOutException> { store.acquire(header(), epoch = 3) }
            val _ = assertFailsWith<FencedOutException> { store.acquire(header(), epoch = 2) }
            assertEquals(3, store.read("run-1")?.epoch)
            assertEquals(5, store.acquire(header(), epoch = 5).epoch)
        }

    @Test
    fun `records come back in the order they were appended`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = null).epoch
            val records = listOf(record(0, callId = 2), record(1, callId = 0), record(2, callId = 1))

            records.forEach { store.append("run-1", epoch, it) }

            assertEquals(records, store.read("run-1")?.records)
            assertEquals(records, store.acquire(header(), epoch = null).records)
        }

    @Test
    fun `failure results round-trip`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = null).epoch
            val failure = JournalRecord(0, 0, "divide", """{"a":1,"b":0}""", CallResult.Failure("Division by zero"))

            store.append("run-1", epoch, failure)

            assertEquals(listOf(failure), store.read("run-1")?.records)
        }

    @Test
    fun `an append with a stale epoch is fenced out and not written`() =
        runTest {
            val store = newStore()
            val stale = store.acquire(header(), epoch = null).epoch
            store.append("run-1", stale, record(0))
            val current = store.acquire(header(), epoch = null).epoch

            val _ = assertFailsWith<FencedOutException> { store.append("run-1", stale, record(1)) }
            val _ = assertFailsWith<FencedOutException> { store.finish("run-1", stale, "done") }

            assertEquals(listOf(record(0)), store.read("run-1")?.records)
            assertNull(store.read("run-1")?.output)
            store.append("run-1", current, record(1))
            assertEquals(listOf(record(0), record(1)), store.read("run-1")?.records)
        }

    @Test
    fun `an append with an epoch the run never had is fenced out`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = null).epoch

            val _ = assertFailsWith<FencedOutException> { store.append("run-1", epoch + 1, record(0)) }
            assertEquals(emptyList(), store.read("run-1")?.records)
        }

    @Test
    fun `a duplicate seq is rejected`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = null).epoch
            store.append("run-1", epoch, record(0))

            assertIllegalState { store.append("run-1", epoch, record(0, callId = 5)) }
            assertEquals(listOf(record(0)), store.read("run-1")?.records)
        }

    @Test
    fun `a duplicate call id is rejected`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = null).epoch
            store.append("run-1", epoch, record(0))

            assertIllegalState { store.append("run-1", epoch, record(1, callId = 0)) }
            assertEquals(listOf(record(0)), store.read("run-1")?.records)
            store.append("run-1", epoch, record(1))
        }

    @Test
    fun `an explicit epoch below 1 is fenced out of a new run`() =
        runTest {
            val store = newStore()

            val _ = assertFailsWith<FencedOutException> { store.acquire(header(), epoch = 0) }
            val _ = assertFailsWith<FencedOutException> { store.acquire(header(), epoch = -5) }
            assertNull(store.read("run-1"))
            assertEquals(1, store.acquire(header(), epoch = 1).epoch)
        }

    @Test
    fun `appending to or finishing a run never acquired fails`() =
        runTest {
            val store = newStore()

            assertIllegalState { store.append("missing", 1, record(0)) }
            assertIllegalState { store.finish("missing", 1, "done") }
            assertNull(store.read("missing"))
        }

    @Test
    fun `a finished run keeps its output and takes no more writes`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = null).epoch
            store.append("run-1", epoch, record(0))

            store.finish("run-1", epoch, "done")

            val _ = assertFailsWith<FencedOutException> { store.append("run-1", epoch, record(1)) }
            val _ = assertFailsWith<FencedOutException> { store.finish("run-1", epoch, "again") }
            val reacquired = store.acquire(header(), epoch = null)
            assertEquals("done", reacquired.output)
            assertEquals(listOf(record(0)), reacquired.records)
            val _ = assertFailsWith<FencedOutException> { store.append("run-1", reacquired.epoch, record(1)) }
        }

    @Test
    fun `runs are independent`() =
        runTest {
            val store = newStore()
            val one = store.acquire(header("one"), epoch = null).epoch
            val two = store.acquire(header("two"), epoch = null).epoch
            store.append("one", one, record(0))

            store.finish("two", two, "done")

            assertEquals(listOf(record(0)), store.read("one")?.records)
            assertNull(store.read("one")?.output)
            assertEquals(emptyList(), store.read("two")?.records)
            assertEquals(1, store.acquire(header("three"), epoch = null).epoch)
        }

    @Test
    fun `concurrent acquires each get an epoch of their own`() =
        runTest {
            val store = newStore()

            val epochs =
                withContext(concurrency) {
                    List(32) { async { store.acquire(header(), epoch = null).epoch } }.awaitAll()
                }

            assertEquals((1L..32L).toList(), epochs.sorted())
            assertEquals(32, store.read("run-1")?.epoch)
        }

    @Test
    fun `racing owners cannot both append`() =
        runTest {
            val store = newStore()
            val old = store.acquire(header(), epoch = null).epoch

            val outcomes =
                withContext(concurrency) {
                    val stale =
                        async {
                            try {
                                store.append("run-1", old, record(0, callId = 7))
                                true
                            } catch (_: FencedOutException) {
                                false
                            }
                        }
                    val takeover = async { store.acquire(header(), epoch = null).epoch }
                    stale.await() to takeover.await()
                }

            val (appended, newEpoch) = outcomes
            // Either the append landed before the takeover, or it was fenced out and wrote nothing.
            val expected = if (appended) listOf(record(0, callId = 7)) else emptyList()
            assertEquals(expected, store.read("run-1")?.records)
            assertEquals(old + 1, newEpoch)
        }

    @Test
    fun `runIds lists the runs whose id starts with the prefix`() =
        runTest {
            val store = newStore()
            val ids = listOf("s1:a", "s1:b", "s10:a", "s2:a")
            ids.forEach { val _ = store.acquire(header(it), epoch = null) }

            assertEquals(setOf("s1:a", "s1:b"), store.runIds("s1:").toSet())
            assertEquals(setOf("s1:a", "s1:b", "s10:a"), store.runIds("s1").toSet())
            assertEquals(ids.toSet(), store.runIds("").toSet())
            assertEquals(listOf("s1:a"), store.runIds("s1:a"))
            assertEquals(emptyList(), store.runIds("s3:"))
        }

    @Test
    fun `runIds treats no character of the prefix as a wildcard`() =
        runTest {
            val store = newStore()
            val ids = listOf("a_b", "axb", "a%b", "a*b", "a?b", "a[b]", "a\\b", "a{b}", "a%7Bb")
            ids.forEach { val _ = store.acquire(header(it), epoch = null) }

            ids.forEach { id -> assertEquals(listOf(id), store.runIds(id), "runIds(\"$id\")") }
            assertEquals(listOf("a%b"), store.runIds("a%b"))
            assertEquals(listOf("a{b}"), store.runIds("a{"))
        }

    @Test
    fun `delete removes a finished run, which can then start again at epoch 1`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = 4).epoch
            store.append("run-1", epoch, record(0))
            store.finish("run-1", epoch, "done")

            assertEquals(true, store.delete("run-1"))

            assertNull(store.read("run-1"))
            assertEquals(emptyList(), store.runIds(""))
            assertIllegalState { store.append("run-1", epoch, record(1)) }
            assertIllegalState { store.finish("run-1", epoch, "again") }
            val again = store.acquire(header().copy(seed = 7), epoch = null)
            assertEquals(Journal(header().copy(seed = 7), epoch = 1, records = emptyList(), output = null), again)
            store.append("run-1", again.epoch, record(0, callId = 3))
            assertEquals(listOf(record(0, callId = 3)), store.read("run-1")?.records)
        }

    @Test
    fun `delete refuses a run that has not finished, and reports a run with no journal`() =
        runTest {
            val store = newStore()
            val epoch = store.acquire(header(), epoch = null).epoch
            store.append("run-1", epoch, record(0))

            assertIllegalState { val _ = store.delete("run-1") }
            assertEquals(false, store.delete("missing"))

            assertEquals(Journal(header(), epoch, listOf(record(0)), output = null), store.read("run-1"))
            store.append("run-1", epoch, record(1))
        }

    @Test
    fun `delete leaves other runs alone`() =
        runTest {
            val store = newStore()
            listOf("s:1", "s:10", "s:2").forEach { runId ->
                val epoch = store.acquire(header(runId), epoch = null).epoch
                store.append(runId, epoch, record(0))
                store.finish(runId, epoch, "done $runId")
            }

            assertEquals(true, store.delete("s:1"))

            assertEquals(setOf("s:10", "s:2"), store.runIds("s:").toSet())
            assertEquals(Journal(header("s:10"), 1, listOf(record(0)), "done s:10"), store.read("s:10"))
            assertEquals(Journal(header("s:2"), 1, listOf(record(0)), "done s:2"), store.read("s:2"))
        }

    @Test
    fun `deleteFinished deletes the finished runs of the prefix that started before the time`() =
        runTest {
            val store = newStore()

            suspend fun run(
                runId: String,
                startedAt: Long,
                finished: Boolean,
            ) {
                val epoch = store.acquire(header(runId).copy(startEpochMs = startedAt), epoch = null).epoch
                store.append(runId, epoch, record(0))
                if (finished) store.finish(runId, epoch, "done")
            }
            run("s:old", startedAt = 100, finished = true)
            run("s:boundary", startedAt = 200, finished = true)
            run("s:new", startedAt = 300, finished = true)
            run("s:running", startedAt = 100, finished = false)
            run("t:old", startedAt = 100, finished = true)

            assertEquals(listOf("s:old"), store.deleteFinished("s:", startedBeforeEpochMs = 200))

            assertEquals(setOf("s:boundary", "s:new", "s:running", "t:old"), store.runIds("").toSet())
            assertEquals(setOf("s:boundary", "t:old"), store.deleteFinished("", startedBeforeEpochMs = 250).toSet())
            assertEquals(setOf("s:new", "s:running"), store.runIds("").toSet())
            assertEquals(emptyList(), store.deleteFinished("", startedBeforeEpochMs = 250))
            assertEquals(1, store.acquire(header("s:old"), epoch = null).epoch)
        }

    @Test
    fun `a delete racing an acquire either removes the finished run first or the run it raised`() =
        runTest {
            val store = newStore()
            repeat(RACE_ROUNDS) { round ->
                val runId = "race-$round"
                val epoch = store.acquire(header(runId), epoch = null).epoch
                store.append(runId, epoch, record(0))
                store.finish(runId, epoch, "done")

                val (deleted, acquired) =
                    withContext(concurrency) {
                        val delete = async { store.delete(runId) }
                        val acquire = async { store.acquire(header(runId).copy(seed = 7), epoch = null) }
                        delete.await() to acquire.await()
                    }

                assertTrue(deleted, "round $round")
                val after = store.read(runId)
                if (acquired.output == null) {
                    // The delete came first: the acquire started the run again, with its own header.
                    assertEquals(Journal(header(runId).copy(seed = 7), 1, emptyList(), null), acquired)
                    assertEquals(acquired, after)
                } else {
                    // The acquire came first and raised the finished run's epoch; the delete then removed it.
                    assertEquals(Journal(header(runId), 2, listOf(record(0)), "done"), acquired)
                    assertNull(after)
                }
            }
        }

    @Test
    fun `an append or finish racing a delete of the finished run writes nothing`() =
        runTest {
            val store = newStore()
            repeat(RACE_ROUNDS) { round ->
                val runId = "race-$round"
                val epoch = store.acquire(header(runId), epoch = null).epoch
                store.finish(runId, epoch, "done")

                val failures =
                    withContext(concurrency) {
                        val append = async { illegalStateOf { store.append(runId, epoch, record(0)) } }
                        val finish = async { illegalStateOf { store.finish(runId, epoch, "again") } }
                        val delete = async { store.delete(runId) }
                        assertTrue(delete.await(), "round $round")
                        listOf(append.await(), finish.await())
                    }

                // Before the delete they are fenced out of the finished run; after it, the run was never acquired.
                failures.forEach { assertNotNull(it, "round $round") }
                assertNull(store.read(runId), "round $round")
            }
        }

    @Test
    fun `a delete racing the finish of a running run removes it only once it has finished`() =
        runTest {
            val store = newStore()
            repeat(RACE_ROUNDS) { round ->
                val runId = "race-$round"
                val epoch = store.acquire(header(runId), epoch = null).epoch
                store.append(runId, epoch, record(0))

                val deleted =
                    withContext(concurrency) {
                        val delete =
                            async {
                                try {
                                    store.delete(runId)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (fenced: FencedOutException) {
                                    fail("round $round: a delete is refused with IllegalStateException, not $fenced")
                                } catch (_: IllegalStateException) {
                                    false
                                }
                            }
                        val finish = async { store.finish(runId, epoch, "done") }
                        finish.await()
                        delete.await()
                    }

                val expected = if (deleted) null else Journal(header(runId), epoch, listOf(record(0)), "done")
                assertEquals(expected, store.read(runId), "round $round")
            }
        }

    @Test
    fun `a caller with no dispatcher of its own never resumes on the store's own threads`() =
        runTest {
            val store = newStore()

            val threads =
                withoutDispatcher {
                    buildList {
                        val epoch = store.acquire(header(), epoch = null).epoch
                        add(Thread.currentThread())
                        store.append("run-1", epoch, record(0))
                        add(Thread.currentThread())
                        val _ = store.read("run-1")
                        add(Thread.currentThread())
                        store.finish("run-1", epoch, "done")
                        add(Thread.currentThread())
                        val _ = store.runIds("")
                        add(Thread.currentThread())
                        val _ = store.delete("run-1")
                        add(Thread.currentThread())
                    }
                }

            assertTrue(threads.none(::isStoreThread), "resumed on ${threads.map { it.name }}")
        }

    private companion object {
        /** How many times each race runs: enough for either order to come up on most machines. */
        const val RACE_ROUNDS = 20
    }
}
