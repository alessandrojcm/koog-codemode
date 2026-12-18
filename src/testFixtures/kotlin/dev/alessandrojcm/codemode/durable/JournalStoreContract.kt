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
import kotlin.time.Instant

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
        JournalHeader(
            runId,
            "hash",
            42,
            Instant.fromEpochMilliseconds(1_700_000_000_000),
            codeModeToolName = "run_code",
        )

    private fun record(
        seq: Long,
        callId: Long = seq,
    ): RecordedCall = RecordedCall(callId, seq, "plus", """{"a":$seq,"b":1}""", RecordedResult.Returned("${seq + 1}"))

    @Test
    fun `the first claim creates the journal at epoch 1`() =
        runTest {
            val store = newStore()

            val journal = store.claim(header(), epoch = null)

            assertEquals(Journal(header(), epoch = 1, calls = emptyList(), programResultJson = null), journal)
            assertEquals(journal, store.read("run-1"))
        }

    @Test
    fun `a header without a code-mode tool keeps none`() =
        runTest {
            val store = newStore()
            val header = header().copy(codeModeToolName = null)

            val journal = store.claim(header, epoch = null)

            assertEquals(header, journal.header)
            assertEquals(header, store.read("run-1")?.header)
        }

    @Test
    fun `a run never claimed reads as null`() =
        runTest {
            assertNull(newStore().read("missing"))
        }

    @Test
    fun `claiming again raises the epoch and keeps the header and records`() =
        runTest {
            val store = newStore()
            val first = store.claim(header(), epoch = null)
            store.recordCall("run-1", first.epoch, record(0))

            val second =
                store
                    .claim(
                        header().copy(randomSeed = 7, programHash = "other", codeModeToolName = "other"),
                        epoch = null,
                    )

            assertEquals(Journal(header(), epoch = 2, calls = listOf(record(0)), programResultJson = null), second)
        }

    @Test
    fun `an explicit epoch must be greater than the current one`() =
        runTest {
            val store = newStore()
            val _ = store.claim(header(), epoch = 3)

            val _ = assertFailsWith<FencedOutException> { store.claim(header(), epoch = 3) }
            val _ = assertFailsWith<FencedOutException> { store.claim(header(), epoch = 2) }
            assertEquals(3, store.read("run-1")?.epoch)
            assertEquals(5, store.claim(header(), epoch = 5).epoch)
        }

    @Test
    fun `records come back in the order they were appended`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = null).epoch
            val records = listOf(record(0, callId = 2), record(1, callId = 0), record(2, callId = 1))

            records.forEach { store.recordCall("run-1", epoch, it) }

            assertEquals(records, store.read("run-1")?.calls)
            assertEquals(records, store.claim(header(), epoch = null).calls)
        }

    @Test
    fun `failure results round-trip`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = null).epoch
            val failure = RecordedCall(0, 0, "divide", """{"a":1,"b":0}""", RecordedResult.Threw("Division by zero"))

            store.recordCall("run-1", epoch, failure)

            assertEquals(listOf(failure), store.read("run-1")?.calls)
        }

    @Test
    fun `an append with a stale epoch is fenced out and not written`() =
        runTest {
            val store = newStore()
            val stale = store.claim(header(), epoch = null).epoch
            store.recordCall("run-1", stale, record(0))
            val current = store.claim(header(), epoch = null).epoch

            val _ = assertFailsWith<FencedOutException> { store.recordCall("run-1", stale, record(1)) }
            val _ = assertFailsWith<FencedOutException> { store.complete("run-1", stale, "done") }

            assertEquals(listOf(record(0)), store.read("run-1")?.calls)
            assertNull(store.read("run-1")?.programResultJson)
            store.recordCall("run-1", current, record(1))
            assertEquals(listOf(record(0), record(1)), store.read("run-1")?.calls)
        }

    @Test
    fun `an append with an epoch the run never had is fenced out`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = null).epoch

            val _ = assertFailsWith<FencedOutException> { store.recordCall("run-1", epoch + 1, record(0)) }
            assertEquals(emptyList(), store.read("run-1")?.calls)
        }

    @Test
    fun `a duplicate seq is rejected`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = null).epoch
            store.recordCall("run-1", epoch, record(0))

            assertIllegalState { store.recordCall("run-1", epoch, record(0, callId = 5)) }
            assertEquals(listOf(record(0)), store.read("run-1")?.calls)
        }

    @Test
    fun `a duplicate call id is rejected`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = null).epoch
            store.recordCall("run-1", epoch, record(0))

            assertIllegalState { store.recordCall("run-1", epoch, record(1, callId = 0)) }
            assertEquals(listOf(record(0)), store.read("run-1")?.calls)
            store.recordCall("run-1", epoch, record(1))
        }

    @Test
    fun `an explicit epoch below 1 is fenced out of a new run`() =
        runTest {
            val store = newStore()

            val _ = assertFailsWith<FencedOutException> { store.claim(header(), epoch = 0) }
            val _ = assertFailsWith<FencedOutException> { store.claim(header(), epoch = -5) }
            assertNull(store.read("run-1"))
            assertEquals(1, store.claim(header(), epoch = 1).epoch)
        }

    @Test
    fun `appending to or finishing a run never claimed fails`() =
        runTest {
            val store = newStore()

            assertIllegalState { store.recordCall("missing", 1, record(0)) }
            assertIllegalState { store.complete("missing", 1, "done") }
            assertNull(store.read("missing"))
        }

    @Test
    fun `a finished run keeps its output and takes no more writes`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = null).epoch
            store.recordCall("run-1", epoch, record(0))

            store.complete("run-1", epoch, "done")

            val _ = assertFailsWith<FencedOutException> { store.recordCall("run-1", epoch, record(1)) }
            val _ = assertFailsWith<FencedOutException> { store.complete("run-1", epoch, "again") }
            val reclaimed = store.claim(header(), epoch = null)
            assertEquals("done", reclaimed.programResultJson)
            assertEquals(listOf(record(0)), reclaimed.calls)
            val _ = assertFailsWith<FencedOutException> { store.recordCall("run-1", reclaimed.epoch, record(1)) }
        }

    @Test
    fun `runs are independent`() =
        runTest {
            val store = newStore()
            val one = store.claim(header("one"), epoch = null).epoch
            val two = store.claim(header("two"), epoch = null).epoch
            store.recordCall("one", one, record(0))

            store.complete("two", two, "done")

            assertEquals(listOf(record(0)), store.read("one")?.calls)
            assertNull(store.read("one")?.programResultJson)
            assertEquals(emptyList(), store.read("two")?.calls)
            assertEquals(1, store.claim(header("three"), epoch = null).epoch)
        }

    @Test
    fun `concurrent claims each get an epoch of their own`() =
        runTest {
            val store = newStore()

            val epochs =
                withContext(concurrency) {
                    List(32) { async { store.claim(header(), epoch = null).epoch } }.awaitAll()
                }

            assertEquals((1L..32L).toList(), epochs.sorted())
            assertEquals(32, store.read("run-1")?.epoch)
        }

    @Test
    fun `racing owners cannot both append`() =
        runTest {
            val store = newStore()
            val old = store.claim(header(), epoch = null).epoch

            val outcomes =
                withContext(concurrency) {
                    val stale =
                        async {
                            try {
                                store.recordCall("run-1", old, record(0, callId = 7))
                                true
                            } catch (_: FencedOutException) {
                                false
                            }
                        }
                    val takeover = async { store.claim(header(), epoch = null).epoch }
                    stale.await() to takeover.await()
                }

            val (appended, newEpoch) = outcomes
            // Either the append landed before the takeover, or it was fenced out and wrote nothing.
            val expected = if (appended) listOf(record(0, callId = 7)) else emptyList()
            assertEquals(expected, store.read("run-1")?.calls)
            assertEquals(old + 1, newEpoch)
        }

    @Test
    fun `listRunIds lists the runs whose id starts with the prefix`() =
        runTest {
            val store = newStore()
            val ids = listOf("s1:a", "s1:b", "s10:a", "s2:a")
            ids.forEach { val _ = store.claim(header(it), epoch = null) }

            assertEquals(setOf("s1:a", "s1:b"), store.listRunIds("s1:").toSet())
            assertEquals(setOf("s1:a", "s1:b", "s10:a"), store.listRunIds("s1").toSet())
            assertEquals(ids.toSet(), store.listRunIds("").toSet())
            assertEquals(listOf("s1:a"), store.listRunIds("s1:a"))
            assertEquals(emptyList(), store.listRunIds("s3:"))
        }

    @Test
    fun `listRunIds treats no character of the prefix as a wildcard`() =
        runTest {
            val store = newStore()
            val ids = listOf("a_b", "axb", "a%b", "a*b", "a?b", "a[b]", "a\\b", "a{b}", "a%7Bb")
            ids.forEach { val _ = store.claim(header(it), epoch = null) }

            ids.forEach { id -> assertEquals(listOf(id), store.listRunIds(id), "listRunIds(\"$id\")") }
            assertEquals(listOf("a%b"), store.listRunIds("a%b"))
            assertEquals(listOf("a{b}"), store.listRunIds("a{"))
        }

    @Test
    fun `delete removes a finished run, which can then start again at epoch 1`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = 4).epoch
            store.recordCall("run-1", epoch, record(0))
            store.complete("run-1", epoch, "done")

            assertEquals(true, store.delete("run-1"))

            assertNull(store.read("run-1"))
            assertEquals(emptyList(), store.listRunIds(""))
            assertIllegalState { store.recordCall("run-1", epoch, record(1)) }
            assertIllegalState { store.complete("run-1", epoch, "again") }
            val again = store.claim(header().copy(randomSeed = 7), epoch = null)
            assertEquals(
                Journal(header().copy(randomSeed = 7), epoch = 1, calls = emptyList(), programResultJson = null),
                again,
            )
            store.recordCall("run-1", again.epoch, record(0, callId = 3))
            assertEquals(listOf(record(0, callId = 3)), store.read("run-1")?.calls)
        }

    @Test
    fun `delete refuses a run that has not finished, and reports a run with no journal`() =
        runTest {
            val store = newStore()
            val epoch = store.claim(header(), epoch = null).epoch
            store.recordCall("run-1", epoch, record(0))

            assertIllegalState { val _ = store.delete("run-1") }
            assertEquals(false, store.delete("missing"))

            assertEquals(Journal(header(), epoch, listOf(record(0)), programResultJson = null), store.read("run-1"))
            store.recordCall("run-1", epoch, record(1))
        }

    @Test
    fun `delete leaves other runs alone`() =
        runTest {
            val store = newStore()
            listOf("s:1", "s:10", "s:2").forEach { runId ->
                val epoch = store.claim(header(runId), epoch = null).epoch
                store.recordCall(runId, epoch, record(0))
                store.complete(runId, epoch, "done $runId")
            }

            assertEquals(true, store.delete("s:1"))

            assertEquals(setOf("s:10", "s:2"), store.listRunIds("s:").toSet())
            assertEquals(Journal(header("s:10"), 1, listOf(record(0)), "done s:10"), store.read("s:10"))
            assertEquals(Journal(header("s:2"), 1, listOf(record(0)), "done s:2"), store.read("s:2"))
        }

    @Test
    fun `deleteFinishedBefore deletes the finished runs of the prefix that started before the time`() =
        runTest {
            val store = newStore()

            suspend fun run(
                runId: String,
                startedAt: Long,
                finished: Boolean,
            ) {
                val epoch =
                    store
                        .claim(header(runId).copy(startedAt = Instant.fromEpochMilliseconds(startedAt)), epoch = null)
                        .epoch
                store.recordCall(runId, epoch, record(0))
                if (finished) store.complete(runId, epoch, "done")
            }
            run("s:old", startedAt = 100, finished = true)
            run("s:boundary", startedAt = 200, finished = true)
            run("s:new", startedAt = 300, finished = true)
            run("s:running", startedAt = 100, finished = false)
            run("t:old", startedAt = 100, finished = true)

            assertEquals(
                listOf("s:old"),
                store.deleteFinishedBefore("s:", startedBefore = Instant.fromEpochMilliseconds(200)),
            )

            assertEquals(setOf("s:boundary", "s:new", "s:running", "t:old"), store.listRunIds("").toSet())
            assertEquals(
                setOf("s:boundary", "t:old"),
                store.deleteFinishedBefore("", startedBefore = Instant.fromEpochMilliseconds(250)).toSet(),
            )
            assertEquals(setOf("s:new", "s:running"), store.listRunIds("").toSet())
            assertEquals(
                emptyList(),
                store.deleteFinishedBefore("", startedBefore = Instant.fromEpochMilliseconds(250)),
            )
            assertEquals(1, store.claim(header("s:old"), epoch = null).epoch)
        }

    @Test
    fun `a delete racing a claim either removes the finished run first or the run it raised`() =
        runTest {
            val store = newStore()
            repeat(RACE_ROUNDS) { round ->
                val runId = "race-$round"
                val epoch = store.claim(header(runId), epoch = null).epoch
                store.recordCall(runId, epoch, record(0))
                store.complete(runId, epoch, "done")

                val (deleted, claimed) =
                    withContext(concurrency) {
                        val delete = async { store.delete(runId) }
                        val claim = async { store.claim(header(runId).copy(randomSeed = 7), epoch = null) }
                        delete.await() to claim.await()
                    }

                assertTrue(deleted, "round $round")
                val after = store.read(runId)
                if (claimed.programResultJson == null) {
                    // The delete came first: the claim started the run again, with its own header.
                    assertEquals(Journal(header(runId).copy(randomSeed = 7), 1, emptyList(), null), claimed)
                    assertEquals(claimed, after)
                } else {
                    // The claim came first and raised the finished run's epoch; the delete then removed it.
                    assertEquals(Journal(header(runId), 2, listOf(record(0)), "done"), claimed)
                    assertNull(after)
                }
            }
        }

    @Test
    fun `a recordCall or complete racing a delete of the finished run writes nothing`() =
        runTest {
            val store = newStore()
            repeat(RACE_ROUNDS) { round ->
                val runId = "race-$round"
                val epoch = store.claim(header(runId), epoch = null).epoch
                store.complete(runId, epoch, "done")

                val failures =
                    withContext(concurrency) {
                        val append = async { illegalStateOf { store.recordCall(runId, epoch, record(0)) } }
                        val finish = async { illegalStateOf { store.complete(runId, epoch, "again") } }
                        val delete = async { store.delete(runId) }
                        assertTrue(delete.await(), "round $round")
                        listOf(append.await(), finish.await())
                    }

                // Before the delete they are fenced out of the finished run; after it, the run was never claimed.
                failures.forEach { assertNotNull(it, "round $round") }
                assertNull(store.read(runId), "round $round")
            }
        }

    @Test
    fun `a delete racing the completion of a running run removes it only once it has finished`() =
        runTest {
            val store = newStore()
            repeat(RACE_ROUNDS) { round ->
                val runId = "race-$round"
                val epoch = store.claim(header(runId), epoch = null).epoch
                store.recordCall(runId, epoch, record(0))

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
                        val finish = async { store.complete(runId, epoch, "done") }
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
                        val epoch = store.claim(header(), epoch = null).epoch
                        add(Thread.currentThread())
                        store.recordCall("run-1", epoch, record(0))
                        add(Thread.currentThread())
                        val _ = store.read("run-1")
                        add(Thread.currentThread())
                        store.complete("run-1", epoch, "done")
                        add(Thread.currentThread())
                        val _ = store.listRunIds("")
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
