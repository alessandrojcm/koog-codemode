package dev.alessandrojcm.codemode.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The [JournalStore] contract between nodes, as tests: two store instances over one backend, each as a node of its own
 * would have it (its own connection or pool), racing over the same runs. [JournalStoreContract] checks one instance;
 * extend both in a store's tests.
 *
 * ```kotlin
 * class DynamoJournalStoreNodesTest : JournalStoreNodesContract() {
 *     override suspend fun newNodes(): Pair<JournalStore, JournalStore> {
 *         val table = freshTable()
 *         return DynamoJournalStore(client(), table) to DynamoJournalStore(client(), table)
 *     }
 * }
 * ```
 *
 * [concurrency] runs the racing nodes; it must be multithreaded. Each race runs [rounds] times, on runs of its own.
 */
abstract class JournalStoreNodesContract(
    private val concurrency: CoroutineDispatcher = Dispatchers.Default,
    private val rounds: Int = DEFAULT_ROUNDS,
) {
    /** Two stores over one backend holding no journals, as two nodes would have them. */
    abstract suspend fun newNodes(): Pair<JournalStore, JournalStore>

    /**
     * Checks what the store keeps of [runId] beyond its [Journal], such as an index, after a race; called with the
     * journal the nodes read. Nothing by default.
     */
    open suspend fun assertConsistent(
        runId: String,
        journal: Journal?,
    ) {
    }

    private fun header(runId: String): JournalHeader = JournalHeader(runId, "hash", 42, 1_700_000_000_000)

    private fun record(
        seq: Long,
        node: String = "node",
    ): JournalRecord = JournalRecord(seq, seq, node, """{"seq":$seq}""", CallResult.Success("$seq"))

    /** What one node did as the owner of a run, the way the library would: replay, append the rest, finish. */
    private data class Owner(
        val node: String,
        val appended: Int,
        val finished: Boolean,
        val fencedOut: Boolean,
        val foundFinished: Boolean,
    )

    private suspend fun JournalStore.runAs(
        node: String,
        runId: String,
        epoch: Long?,
        start: CompletableDeferred<Unit>,
    ): Owner {
        start.await()
        val journal =
            try {
                acquire(header(runId), epoch)
            } catch (_: FencedOutException) {
                null
            }
        return when {
            journal == null -> Owner(node, 0, finished = false, fencedOut = true, foundFinished = false)
            journal.output != null -> Owner(node, 0, finished = false, fencedOut = false, foundFinished = true)
            else -> own(node, journal)
        }
    }

    /** Appends [CALLS] records to [journal]'s run after those it holds, then finishes it, until fenced out. */
    private suspend fun JournalStore.own(
        node: String,
        journal: Journal,
    ): Owner {
        val runId = journal.header.runId
        var appended = 0
        return try {
            repeat(CALLS) {
                append(runId, journal.epoch, record(journal.records.size.toLong() + it, node))
                appended++
            }
            finish(runId, journal.epoch, node)
            Owner(node, appended, finished = true, fencedOut = false, foundFinished = false)
        } catch (_: FencedOutException) {
            Owner(node, appended, finished = false, fencedOut = true, foundFinished = false)
        }
    }

    /** Runs [a] and [b] at once on [concurrency], released together, and returns both results. */
    private suspend fun <A, B> race(
        a: suspend (CompletableDeferred<Unit>) -> A,
        b: suspend (CompletableDeferred<Unit>) -> B,
    ): Pair<A, B> =
        withContext(concurrency) {
            val start = CompletableDeferred<Unit>()
            val first = async { a(start) }
            val second = async { b(start) }
            start.complete(Unit)
            first.await() to second.await()
        }

    @Test
    fun `two nodes racing over a run leave exactly one owner, and the other writes nothing once fenced out`() =
        runTest(timeout = TIMEOUT) {
            val (a, b) = newNodes()
            repeat(rounds) { round ->
                val runId = "race-$round"
                val owners =
                    race({ a.runAs("a", runId, epoch = null, it) }, { b.runAs("b", runId, epoch = null, it) }).toList()

                val journal = checkNotNull(a.read(runId))
                val winner = owners.single { it.finished }
                val loser = owners.single { it != winner }
                assertTrue(loser.fencedOut || loser.foundFinished, "round $round: $owners")
                assertEquals(winner.node, journal.output)
                assertEquals(2, journal.epoch)
                assertEquals(journal.records.indices.map { it.toLong() }, journal.records.map { it.seq })
                // Every append that returned is in the journal, and nothing else: the loser's writes stop at the
                // takeover, and they all come before the winner's.
                assertEquals(winner.appended, journal.records.count { it.tool == winner.node })
                assertEquals(loser.appended, journal.records.count { it.tool == loser.node })
                assertEquals(journal.records.sortedBy { if (it.tool == loser.node) 0 else 1 }, journal.records)
                assertConsistent(runId, journal)
            }
        }

    @Test
    fun `two nodes racing for one explicit epoch leave exactly one owner`() =
        runTest(timeout = TIMEOUT) {
            val (a, b) = newNodes()
            repeat(rounds) { round ->
                val runId = "explicit-$round"
                val owners =
                    race({ a.runAs("a", runId, epoch = 7, it) }, { b.runAs("b", runId, epoch = 7, it) }).toList()

                val journal = checkNotNull(b.read(runId))
                val winner = owners.single { it.finished }
                val loser = owners.single { !it.finished }
                assertEquals(Owner(loser.node, 0, false, fencedOut = true, foundFinished = false), loser)
                assertEquals(7, journal.epoch)
                assertEquals(winner.node, journal.output)
                assertEquals(List(CALLS) { record(it.toLong(), winner.node) }, journal.records)
                assertConsistent(runId, journal)
            }
        }

    @Test
    fun `a stale owner's appends and finish racing a takeover land before it or not at all`() =
        runTest(timeout = TIMEOUT) {
            val (a, b) = newNodes()
            repeat(rounds) { round ->
                val runId = "takeover-$round"
                val stale = a.acquire(header(runId), epoch = null)
                val (staleOwner, takeover) =
                    race(
                        {
                            it.await()
                            a.own("a", stale)
                        },
                        {
                            it.await()
                            b.acquire(header(runId), epoch = null)
                        },
                    )

                val journal = checkNotNull(b.read(runId))
                // What the new owner saw at its takeover is what the journal holds: nothing the stale owner sent after
                // the takeover landed, and it could not finish the run unless before the takeover.
                assertEquals(takeover.records, journal.records)
                assertEquals(staleOwner.appended, journal.records.size)
                assertEquals(takeover.output, journal.output)
                assertEquals(if (staleOwner.finished) "a" else null, journal.output)
                assertEquals(stale.epoch + 1, journal.epoch)
                assertConsistent(runId, journal)
            }
        }

    @Test
    fun `a node deleting a finished run while another acquires it leaves the run gone or started again`() =
        runTest(timeout = TIMEOUT) {
            val (a, b) = newNodes()
            repeat(rounds) { round ->
                val runId = "delete-$round"
                val epoch = a.acquire(header(runId), epoch = null).epoch
                a.append(runId, epoch, record(0, "a"))
                a.finish(runId, epoch, "a")

                val (deleted, acquired) =
                    race(
                        {
                            it.await()
                            a.delete(runId)
                        },
                        {
                            it.await()
                            b.acquire(header(runId).copy(seed = 7), epoch = null)
                        },
                    )

                assertTrue(deleted, "round $round")
                val journal = b.read(runId)
                if (acquired.output == null) {
                    assertEquals(Journal(header(runId).copy(seed = 7), 1, emptyList(), null), acquired)
                    assertEquals(acquired, journal)
                } else {
                    assertEquals(Journal(header(runId), 2, listOf(record(0, "a")), "a"), acquired)
                    assertEquals(null, journal)
                }
                assertConsistent(runId, journal)
            }
        }

    @Test
    fun `reads are consistent snapshots while another node appends and finishes`() =
        runTest(timeout = TIMEOUT) {
            val (writer, reader) = newNodes()
            val epoch = writer.acquire(header("run"), epoch = null).epoch
            val total = 200

            val snapshots =
                withContext(concurrency) {
                    val reads =
                        async {
                            buildList {
                                do {
                                    val journal = checkNotNull(reader.read("run"))
                                    add(journal)
                                } while (journal.output == null)
                            }
                        }
                    repeat(total) { writer.append("run", epoch, record(it.toLong())) }
                    writer.finish("run", epoch, "done")
                    reads.await()
                }

            snapshots.forEach { journal ->
                assertEquals(List(journal.records.size) { record(it.toLong()) }, journal.records)
                if (journal.output != null) {
                    assertEquals(total, journal.records.size, "the output only shows with every record before it")
                }
            }
            assertEquals(
                snapshots.map { it.records.size },
                snapshots.map { it.records.size }.sorted(),
                "records only ever grow",
            )
            assertConsistent("run", snapshots.last())
        }

    @Test
    fun `concurrent acquires from two nodes each get an epoch of their own`() =
        runTest(timeout = TIMEOUT) {
            val (a, b) = newNodes()

            val epochs =
                withContext(concurrency) {
                    List(PER_NODE_ACQUIRES) { i ->
                        val store = if (i % 2 == 0) a else b
                        async { store.acquire(header("run"), epoch = null).epoch }
                    }.awaitAll()
                }

            assertEquals((1L..PER_NODE_ACQUIRES).toList(), epochs.sorted())
            assertEquals(PER_NODE_ACQUIRES.toLong(), a.read("run")?.epoch)
        }

    companion object {
        /** How many times each race runs by default. */
        const val DEFAULT_ROUNDS: Int = 40
        private const val CALLS = 3
        private const val PER_NODE_ACQUIRES = 32
        private val TIMEOUT = 120.seconds
    }
}
