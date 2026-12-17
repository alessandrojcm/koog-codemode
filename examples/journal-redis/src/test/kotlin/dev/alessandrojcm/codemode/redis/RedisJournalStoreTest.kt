package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.CallResult
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.redis.Journals.header
import dev.alessandrojcm.codemode.redis.Journals.record
import io.lettuce.core.RedisCommandExecutionException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the JournalStore contract can't check with one store: nodes racing over a run on connections of their own,
 * scripts that fail, exact epochs, and the durability waits. Redis runs with AOF on, for [RedisDurability.Fsynced].
 */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisJournalStoreTest {
    /** What one node did as the owner of a run, the way the library would: replay, append the rest, finish. */
    private data class Attempt(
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
    ): Attempt {
        start.await()
        val journal =
            try {
                acquire(header(runId), epoch)
            } catch (_: FencedOutException) {
                null
            }
        return when {
            journal == null -> Attempt(node, 0, finished = false, fencedOut = true, foundFinished = false)
            journal.output != null -> Attempt(node, 0, finished = false, fencedOut = false, foundFinished = true)
            else -> own(node, journal)
        }
    }

    /** Appends [CALLS] records to the [journal]'s run after those it holds, then finishes it, until fenced out. */
    private suspend fun JournalStore.own(
        node: String,
        journal: Journal,
    ): Attempt {
        val runId = journal.header.runId
        var appended = 0
        return try {
            repeat(CALLS) {
                append(runId, journal.epoch, record(journal.records.size.toLong() + it, node))
                appended++
            }
            finish(runId, journal.epoch, node)
            Attempt(node, appended, finished = true, fencedOut = false, foundFinished = false)
        } catch (_: FencedOutException) {
            Attempt(node, appended, finished = false, fencedOut = true, foundFinished = false)
        }
    }

    /** Two nodes' stores on one prefix, each with a client and connection of its own. */
    private fun twoNodes(): Triple<String, RedisJournalStore, RedisJournalStore> {
        val prefix = redis.freshPrefix()
        return Triple(
            prefix,
            RedisJournalStore(redis.connect("node-a"), prefix),
            RedisJournalStore(redis.connect("node-b"), prefix),
        )
    }

    @Test
    fun `two nodes racing over a run leave exactly one owner, and the other writes nothing once fenced out`() =
        runTest(timeout = 120.seconds) {
            val (prefix, a, b) = twoNodes()
            repeat(ROUNDS) { round ->
                val runId = "race-$round"
                val start = CompletableDeferred<Unit>()
                val attempts =
                    withContext(raceThreads) {
                        val first = async { a.runAs("a", runId, epoch = null, start) }
                        val second = async { b.runAs("b", runId, epoch = null, start) }
                        start.complete(Unit)
                        listOf(first, second).awaitAll()
                    }

                val journal = checkNotNull(a.read(runId))
                val winner = attempts.single { it.finished }
                val loser = attempts.single { it != winner }
                assertTrue(loser.fencedOut || loser.foundFinished, "round $round: $attempts")
                assertEquals(winner.node, journal.output)
                assertEquals(2, journal.epoch)
                // Every append that returned is in the journal, and nothing else: the loser's writes stop at the
                // takeover, and they all come before the winner's.
                assertEquals(journal.records, redis.admin.assertConsistent(prefix, runId))
                assertEquals(winner.appended, journal.records.count { it.tool == winner.node })
                assertEquals(loser.appended, journal.records.count { it.tool == loser.node })
                assertEquals(journal.records.sortedBy { if (it.tool == loser.node) 0 else 1 }, journal.records)
            }
        }

    @Test
    fun `two nodes racing for one explicit epoch leave exactly one owner`() =
        runTest(timeout = 120.seconds) {
            val (prefix, a, b) = twoNodes()
            repeat(ROUNDS) { round ->
                val runId = "explicit-$round"
                val start = CompletableDeferred<Unit>()
                val attempts =
                    withContext(raceThreads) {
                        val first = async { a.runAs("a", runId, epoch = 7, start) }
                        val second = async { b.runAs("b", runId, epoch = 7, start) }
                        start.complete(Unit)
                        listOf(first, second).awaitAll()
                    }

                val journal = checkNotNull(b.read(runId))
                val winner = attempts.single { it.finished }
                val loser = attempts.single { !it.finished }
                assertEquals(Attempt(loser.node, 0, false, fencedOut = true, foundFinished = false), loser)
                assertEquals(7, journal.epoch)
                assertEquals(winner.node, journal.output)
                assertEquals(List(CALLS) { record(it.toLong(), winner.node) }, journal.records)
                val _ = redis.admin.assertConsistent(prefix, runId)
            }
        }

    @Test
    fun `a stale owner's appends and finish racing a takeover land before it or not at all`() =
        runTest(timeout = 120.seconds) {
            val (prefix, a, b) = twoNodes()
            repeat(ROUNDS) { round ->
                val runId = "takeover-$round"
                val stale = a.acquire(header(runId), epoch = null)
                val start = CompletableDeferred<Unit>()
                val (staleAppends, takeover) =
                    withContext(raceThreads) {
                        val writes =
                            async {
                                start.await()
                                a.own("a", stale)
                            }
                        val acquire =
                            async {
                                start.await()
                                b.acquire(header(runId), epoch = null)
                            }
                        start.complete(Unit)
                        writes.await() to acquire.await()
                    }

                val journal = checkNotNull(b.read(runId))
                // What the new owner saw at its takeover is what the journal holds: nothing the stale owner sent
                // after the takeover landed, and it could not finish the run unless before the takeover.
                assertEquals(takeover.records, journal.records)
                assertEquals(staleAppends.appended, journal.records.size)
                assertEquals(takeover.output, journal.output)
                assertEquals(if (staleAppends.finished) "a" else null, journal.output)
                assertEquals(stale.epoch + 1, journal.epoch)
                val _ = redis.admin.assertConsistent(prefix, runId)
            }
        }

    @Test
    fun `reads are consistent snapshots while another node appends and finishes`() =
        runTest(timeout = 60.seconds) {
            val (prefix, writer, reader) = twoNodes()
            val epoch = writer.acquire(header("run"), epoch = null).epoch
            val total = 200

            val snapshots =
                withContext(raceThreads) {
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
            val _ = redis.admin.assertConsistent(prefix, "run")
        }

    @Test
    fun `a call id is journaled once`() =
        runTest {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            store.append("run", epoch, record(0))

            val _ = assertFailsWith<IllegalStateException> { store.append("run", epoch, record(1).copy(callId = 0)) }
            assertEquals(listOf(record(0)), redis.admin.assertConsistent(prefix, "run"))
        }

    @Test
    fun `a caller with no dispatcher of its own, like a suspend main, never resumes on Lettuce's event loop`() =
        runTest {
            val journals = RedisJournalStore(redis.shared, redis.freshPrefix())
            val snapshots = RedisSnapshotStore(redis.shared, redis.freshPrefix())

            val threads =
                withoutDispatcher {
                    buildList {
                        val _ = journals.acquire(header("run"), epoch = null)
                        add(Thread.currentThread().name)
                        val _ = journals.read("run")
                        add(Thread.currentThread().name)
                        val _ = snapshots.latest("run", "build")
                        add(Thread.currentThread().name)
                    }
                }

            assertTrue(threads.none { it.startsWith("lettuce-") }, "resumed on $threads")
        }

    /** Runs [block] in a coroutine with no dispatcher, as `suspend fun main` does, and returns its result. */
    private suspend fun <T> withoutDispatcher(block: suspend () -> T): T {
        val result = CompletableDeferred<T>()
        block.startCoroutine(Continuation(EmptyCoroutineContext) { val _ = result.completeWith(it) })
        return result.await()
    }

    @Test
    fun `epochs beyond what a Lua number holds exactly stay exact`() =
        runTest {
            val store = RedisJournalStore(redis.shared, redis.freshPrefix())
            // 2^53 + 1 is the first integer a double can't hold: as a Lua number it would read as 2^53.
            val big = (1L shl 53) + 1

            assertEquals(big, store.acquire(header("run"), epoch = big).epoch)
            val _ = assertFailsWith<FencedOutException> { store.acquire(header("run"), epoch = big) }
            assertEquals(big + 1, store.acquire(header("run"), epoch = null).epoch)
            val _ = assertFailsWith<FencedOutException> { store.append("run", big, record(0)) }
            store.append("run", big + 1, record(0))
            assertEquals(Long.MAX_VALUE, store.acquire(header("run"), epoch = Long.MAX_VALUE).epoch)

            // There is no epoch after Long.MAX_VALUE: Redis refuses to overflow, and nothing changes.
            val _ = assertFailsWith<RedisCommandExecutionException> { store.acquire(header("run"), epoch = null) }
            assertEquals(Journal(header("run"), Long.MAX_VALUE, listOf(record(0)), null), store.read("run"))
        }

    @Test
    fun `an explicit epoch below 1 is fenced out of a new run`() =
        runTest {
            val store = RedisJournalStore(redis.shared, redis.freshPrefix())

            val _ = assertFailsWith<FencedOutException> { store.acquire(header("run"), epoch = 0) }
            val _ = assertFailsWith<FencedOutException> { store.acquire(header("run"), epoch = -5) }
            assertNull(store.read("run"))
        }

    @Test
    fun `run ids with braces and percent signs get keys of their own`() =
        runTest {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.shared, prefix)
            val runIds = listOf("a}b", "a%7Db", "{a}", "%7Ba%7D", "", "}")

            runIds.forEachIndexed { i, runId ->
                val epoch = store.acquire(header(runId), epoch = (i + 1).toLong()).epoch
                store.append(runId, epoch, record(0, node = "run $i"))
            }

            runIds.forEachIndexed { i, runId ->
                val journal = checkNotNull(store.read(runId))
                assertEquals((i + 1).toLong(), journal.epoch)
                assertEquals(listOf(record(0, node = "run $i")), journal.records)
            }
            assertEquals(
                runIds.size * 3,
                redis.admin
                    .sync()
                    .keys("$prefix*")
                    .size,
            )
        }

    @Test
    fun `stores with different prefixes keep separate journals, and a prefix may not hold braces`() =
        runTest {
            val one = RedisJournalStore(redis.shared, redis.freshPrefix())
            val two = RedisJournalStore(redis.shared, redis.freshPrefix())

            val _ = one.acquire(header("run"), epoch = null)

            assertNull(two.read("run"))
            val _ = assertFailsWith<IllegalArgumentException> { RedisJournalStore(redis.shared, "app{1}:") }
            val _ = assertFailsWith<IllegalArgumentException> { RedisSnapshotStore(redis.shared, "app}") }
        }

    @Test
    fun `a server out of memory refuses the scripts before they write, and reads still work`() =
        runTest {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            store.append("run", epoch, record(0))

            redis.admin.sync().configSet("maxmemory", "1")
            try {
                listOf(
                    assertFailsWith<RedisCommandExecutionException> { store.append("run", epoch, record(1)) },
                    assertFailsWith<RedisCommandExecutionException> { store.finish("run", epoch, "done") },
                    assertFailsWith<RedisCommandExecutionException> { store.acquire(header("run"), epoch = null) },
                ).forEach { assertTrue(it.message.orEmpty().startsWith("OOM"), it.message) }
                assertEquals(Journal(header("run"), epoch, listOf(record(0)), null), store.read("run"))
            } finally {
                redis.admin.sync().configSet("maxmemory", "0")
            }

            store.append("run", epoch, record(1))
            assertEquals(listOf(record(0), record(1)), redis.admin.assertConsistent(prefix, "run"))
        }

    @Test
    fun `a key of the wrong type fails a script before it writes`() =
        runTest {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            store.append("run", epoch, record(0))
            val records = RedisKeys(prefix).records("run").decodeToString()
            val index = RedisKeys(prefix).index("run").decodeToString()
            // Something else overwrote the records list: the append must not write the index and then fail.
            val saved = redis.admin.sync().lrange(records, 0, -1)
            val _ = redis.admin.sync().del(records)
            val _ = redis.admin.sync().set(records, "not a list")

            val failure = assertFailsWith<RedisCommandExecutionException> { store.append("run", epoch, record(1)) }

            assertTrue(failure.message.orEmpty().startsWith("CODEMODE_CORRUPT"), failure.message)
            assertEquals(mapOf("seq:0" to "0", "call:0" to "0"), redis.admin.sync().hgetall(index))
            val _ = redis.admin.sync().del(records)
            val _ = redis.admin.sync().rpush(records, *saved.toTypedArray())
            store.append("run", epoch, record(1))
            assertEquals(listOf(record(0), record(1)), redis.admin.assertConsistent(prefix, "run"))
        }

    @Test
    fun `scripts flushed from the server's cache are sent again`() =
        runTest {
            val store = RedisJournalStore(redis.shared, redis.freshPrefix())
            val epoch = store.acquire(header("run"), epoch = null).epoch

            val _ = redis.admin.sync().scriptFlush()
            store.append("run", epoch, record(0))
            val _ = redis.admin.sync().scriptFlush()
            store.finish("run", epoch, "done")
            val _ = redis.admin.sync().scriptFlush()

            assertEquals(Journal(header("run"), epoch, listOf(record(0)), "done"), store.read("run"))
            assertEquals(
                listOf(true),
                redis.admin
                    .sync()
                    .scriptExists(RedisScript.READ.sha),
            )
        }

    @Test
    fun `outputs, failure messages and arguments round-trip byte for byte`() =
        runTest {
            val store = RedisJournalStore(redis.shared, redis.freshPrefix())
            val epoch = store.acquire(header("run"), epoch = null).epoch
            val failure =
                record(0).copy(
                    argsJson = """{ "text" : "tab\t, \"quote\", é" }""",
                    result = CallResult.Failure("bad \u0000 input, ü, 🚀"),
                )
            val success = record(1).copy(result = CallResult.Success("1.50"))
            store.append("run", epoch, failure)
            store.append("run", epoch, success)
            store.finish("run", epoch, "out\u0000put\n")

            assertEquals(Journal(header("run"), epoch, listOf(failure, success), "out\u0000put\n"), store.read("run"))
        }

    @Test
    fun `with Fsynced, writes return once the AOF has them`() =
        runTest(timeout = 30.seconds) {
            val prefix = redis.freshPrefix()
            val store =
                RedisJournalStore(redis.connect("fsynced"), prefix, RedisDurability.Fsynced(timeout = 5.seconds))

            val epoch = store.acquire(header("run"), epoch = null).epoch
            store.append("run", epoch, record(0))
            store.finish("run", epoch, "done")

            assertEquals(Journal(header("run"), epoch, listOf(record(0)), "done"), store.read("run"))
        }

    @Test
    fun `with Replicated and no replica, a write fails its wait but stays applied`() =
        runTest(timeout = 30.seconds) {
            val prefix = redis.freshPrefix()
            val durability = RedisDurability.Replicated(1, 200.milliseconds)
            val waiting = RedisJournalStore(redis.connect("replicated"), prefix, durability)
            val plain = RedisJournalStore(redis.shared, prefix)
            val epoch = plain.acquire(header("run"), epoch = null).epoch

            val failure = assertFailsWith<RedisDurabilityException> { waiting.append("run", epoch, record(0)) }

            assertEquals(durability, failure.durability)
            // The write stands: a recovery replays it, as for any write whose reply was lost.
            assertEquals(listOf(record(0)), redis.admin.assertConsistent(prefix, "run"))
        }

    companion object {
        private const val ROUNDS = 40
        private const val CALLS = 3

        @Container
        @JvmField
        val redis = RedisContainer("--appendonly", "yes", "--appendfsync", "everysec")
    }
}
