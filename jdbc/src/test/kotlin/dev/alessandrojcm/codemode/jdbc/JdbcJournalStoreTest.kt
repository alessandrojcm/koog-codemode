package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.CallResult
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalRecord
import dev.alessandrojcm.codemode.durable.JournalStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What the JournalStore contract can't check with one store: several nodes on one database, and failing writes. */
class JdbcJournalStoreTest {
    private fun header(runId: String): JournalHeader = JournalHeader(runId, "hash", 42, 1_700_000_000_000)

    private fun record(
        seq: Long,
        node: String = "node",
    ): JournalRecord = JournalRecord(seq, seq, node, """{"seq":$seq}""", CallResult.Success("$seq"))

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

    /** Appends [CALLS] records to the [acquired] run, then finishes it, until fenced out. */
    private suspend fun JournalStore.own(
        node: String,
        acquired: Journal,
    ): Attempt {
        val runId = acquired.header.runId
        val journal = acquired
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

    private suspend fun twoNodes(block: suspend (JdbcJournalStore, JdbcJournalStore) -> Unit) {
        val prefix = freshTables()
        TestPostgres.pool(size = 4).use { a ->
            TestPostgres.pool(size = 4).use { b ->
                block(JdbcJournalStore(a, prefix), JdbcJournalStore(b, prefix))
            }
        }
    }

    @Test
    fun `two nodes racing over a run leave exactly one owner, and the other writes nothing once fenced out`() =
        runTest(timeout = 120.seconds) {
            twoNodes { a, b ->
                repeat(ROUNDS) { round ->
                    val runId = "race-$round"
                    val start = CompletableDeferred<Unit>()
                    val attempts =
                        withContext(TestPostgres.threads) {
                            val first = async { a.runAs("a", runId, epoch = null, start) }
                            val second = async { b.runAs("b", runId, epoch = null, start) }
                            start.complete(Unit)
                            listOf(first, second).awaitAll()
                        }

                    val journal = checkNotNull(a.read(runId))
                    val winners = attempts.filter { it.finished }
                    assertEquals(1, winners.size, "round $round: $attempts")
                    val winner = winners.single()
                    val loser = attempts.single { it != winner }
                    assertTrue(loser.fencedOut || loser.foundFinished, "round $round: $attempts")
                    assertEquals(winner.node, journal.output)
                    assertEquals(2, journal.epoch)
                    assertEquals(journal.records.indices.map { it.toLong() }, journal.records.map { it.seq })
                    // Every append that returned is in the journal, and nothing else: the loser's writes stop at
                    // the takeover, and they all come before the winner's.
                    assertEquals(winner.appended, journal.records.count { it.tool == winner.node })
                    assertEquals(loser.appended, journal.records.count { it.tool == loser.node })
                    assertEquals(
                        journal.records.sortedBy { if (it.tool == loser.node) 0 else 1 },
                        journal.records,
                    )
                }
            }
        }

    @Test
    fun `two nodes racing for one explicit epoch leave exactly one owner`() =
        runTest(timeout = 120.seconds) {
            twoNodes { a, b ->
                repeat(ROUNDS) { round ->
                    val runId = "explicit-$round"
                    val start = CompletableDeferred<Unit>()
                    val attempts =
                        withContext(TestPostgres.threads) {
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
                }
            }
        }

    @Test
    fun `a statement timeout mid-write writes nothing and leaves the journal usable`() =
        runTest(timeout = 60.seconds) {
            val prefix = freshTables()
            TestPostgres.pool(size = 2, statementTimeoutMs = 300).use { pool ->
                val store = JdbcJournalStore(pool, prefix)
                val epoch = store.acquire(header("run"), epoch = null).epoch
                store.append("run", epoch, record(0))

                lockingRun(prefix, "run") {
                    val appendTimeout = assertFailsWith<SQLException> { store.append("run", epoch, record(1)) }
                    val finishTimeout = assertFailsWith<SQLException> { store.finish("run", epoch, "done") }
                    assertEquals(QUERY_CANCELED, appendTimeout.sqlState)
                    assertEquals(QUERY_CANCELED, finishTimeout.sqlState)
                }

                assertEquals(Journal(header("run"), epoch, listOf(record(0)), null), store.read("run"))
                store.append("run", epoch, record(1))
                store.finish("run", epoch, "done")
                assertEquals(Journal(header("run"), epoch, listOf(record(0), record(1)), "done"), store.read("run"))
            }
        }

    @Test
    fun `a connection lost mid-write writes nothing and leaves the journal usable`() =
        runTest(timeout = 60.seconds) {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch

            lockingRun(prefix, "run") {
                withContext(TestPostgres.threads) {
                    val append = async { assertFailsWith<SQLException> { store.append("run", epoch, record(0)) } }
                    terminateBackendWaitingOn("${prefix}records")
                    val _ = append.await()
                }
            }

            assertEquals(Journal(header("run"), epoch, emptyList(), null), store.read("run"))
            store.append("run", epoch, record(0))
            assertEquals(listOf(record(0)), store.read("run")?.records)
        }

    @Test
    fun `a failed commit writes nothing`() =
        runTest {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            val failing = JdbcJournalStore(FailingCommits(TestPostgres.shared, commitFirst = false), prefix)

            val _ = assertFailsWith<SQLException> { failing.append("run", epoch, record(0)) }
            val _ = assertFailsWith<SQLException> { failing.finish("run", epoch, "done") }

            assertEquals(Journal(header("run"), epoch, emptyList(), null), store.read("run"))
        }

    @Test
    fun `a commit whose reply is lost leaves the whole record, once`() =
        runTest {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            val failing = JdbcJournalStore(FailingCommits(TestPostgres.shared, commitFirst = true), prefix)

            val _ = assertFailsWith<SQLException> { failing.append("run", epoch, record(0)) }

            // The write happened: a recovery replays it rather than running the call again.
            val reacquired = store.acquire(header("run"), epoch = null)
            assertEquals(listOf(record(0)), reacquired.records)
        }

    @Test
    fun `a call id is journaled once`() =
        runTest {
            val store = JdbcJournalStore(TestPostgres.shared, freshTables())
            val epoch = store.acquire(header("run"), epoch = null).epoch
            store.append("run", epoch, record(0))

            val _ = assertFailsWith<IllegalStateException> { store.append("run", epoch, record(1).copy(callId = 0)) }
            assertEquals(listOf(record(0)), store.read("run")?.records)
        }

    @Test
    fun `failure messages and outputs with NUL characters round-trip`() =
        runTest {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            val failure = record(0).copy(result = CallResult.Failure("bad \u0000 input"))
            store.append("run", epoch, failure)
            store.finish("run", epoch, "out\u0000put")

            val journal = checkNotNull(store.read("run"))
            assertEquals(listOf(failure), journal.records)
            assertEquals("out\u0000put", journal.output)
            assertEquals(
                """"bad \u0000 input"""" to """"out\u0000put"""",
                TestPostgres.shared.selectPair(
                    "SELECT (SELECT result FROM ${prefix}records), output FROM ${prefix}runs",
                ),
            )
        }

    @Test
    fun `stored outputs read back as text in SQL`() =
        runTest {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            val message = """say "hi""""
            val output = "line one\nline two"
            store.append("run", epoch, record(0).copy(result = CallResult.Failure(message)))
            store.finish("run", epoch, output)

            assertEquals(
                message to output,
                TestPostgres.shared.selectPair(
                    "SELECT (SELECT result::json #>> '{}' FROM ${prefix}records), output::json #>> '{}' " +
                        "FROM ${prefix}runs",
                ),
            )
        }

    private fun DataSource.selectPair(sql: String): Pair<String, String> =
        connection.use { connection ->
            connection.prepareStatement(sql).use { statement ->
                statement.executeQuery().use { rows ->
                    check(rows.next())
                    rows.getString(1) to rows.getString(2)
                }
            }
        }

    @Test
    fun `an explicit epoch below 1 is fenced out of a new run`() =
        runTest {
            val store = JdbcJournalStore(TestPostgres.shared, freshTables())

            val _ = assertFailsWith<FencedOutException> { store.acquire(header("run"), epoch = 0) }
            assertNull(store.read("run"))
        }

    @Test
    fun `stores with different prefixes keep separate journals`() =
        runTest {
            val one = JdbcJournalStore(TestPostgres.shared, freshTables())
            val two = JdbcJournalStore(TestPostgres.shared, freshTables())

            val _ = one.acquire(header("run"), epoch = null)

            assertNull(two.read("run"))
        }

    /** Holds [runId]'s row lock in a transaction of its own while [block] runs, as a slow writer would. */
    private suspend fun lockingRun(
        prefix: String,
        runId: String,
        block: suspend () -> Unit,
    ) {
        // Blocking JDBC on the test's thread: these calls return at once, and the finally must not suspend.
        TestPostgres.shared.connection.use { connection ->
            connection.autoCommit = false
            try {
                connection.prepareStatement("SELECT 1 FROM ${prefix}runs WHERE run_id = ? FOR UPDATE").use {
                    it.setString(1, runId)
                    it.executeQuery().close()
                }
                block()
            } finally {
                connection.rollback()
                connection.autoCommit = true
            }
        }
    }

    /** Waits until a backend is blocked on a lock in a statement on [table], then kills its connection. */
    private suspend fun terminateBackendWaitingOn(table: String) {
        val pid = awaitBackendWaitingOn(table)
        TestPostgres.withConnection { connection ->
            connection.prepareStatement("SELECT pg_terminate_backend(?)").use { statement ->
                statement.setInt(1, pid)
                statement.executeQuery().close()
            }
        }
    }

    /** The process id of a backend blocked on a lock in a statement on [table], once there is one. Call on IO. */
    private suspend fun awaitBackendWaitingOn(table: String): Int {
        repeat(POLLS) {
            val pid =
                TestPostgres.withConnection { connection ->
                    connection
                        .prepareStatement(
                            "SELECT pid FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE ?",
                        ).use { statement ->
                            statement.setString(1, "%$table%")
                            statement.executeQuery().use { if (it.next()) it.getInt(1) else null }
                        }
                }
            if (pid != null) {
                return pid
            }
            delay(POLL_INTERVAL_MS)
        }
        error("No backend blocked on $table")
    }

    @Test
    fun `an acquire from another node waits for an append in flight and returns its record`() =
        runTest(timeout = 60.seconds) {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.acquire(header("run"), epoch = null).epoch
            val gate = PausedCommits(TestPostgres.shared)
            val owner = JdbcJournalStore(gate, prefix)

            val takenOver =
                withContext(TestPostgres.threads) {
                    val append = async { owner.append("run", epoch, record(0)) }
                    gate.awaitPaused()
                    val takeover = async { store.acquire(header("run"), epoch = null) }
                    val _ = awaitBackendWaitingOn("${prefix}runs")
                    gate.resume()
                    append.await()
                    takeover.await()
                }

            assertEquals(Journal(header("run"), epoch + 1, listOf(record(0)), null), takenOver)
        }

    @Test
    fun `an append queued behind another node's acquire is fenced out and writes nothing`() =
        runTest(timeout = 60.seconds) {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val stale = store.acquire(header("run"), epoch = null).epoch
            val gate = PausedCommits(TestPostgres.shared)
            val newOwner = JdbcJournalStore(gate, prefix)

            withContext(TestPostgres.threads) {
                val takeover = async { newOwner.acquire(header("run"), epoch = null) }
                gate.awaitPaused()
                val append = async { assertFailsWith<FencedOutException> { store.append("run", stale, record(0)) } }
                val finish = async { assertFailsWith<FencedOutException> { store.finish("run", stale, "done") } }
                val _ = awaitBackendWaitingOn("${prefix}records")
                val _ = awaitBackendWaitingOn("UPDATE ${prefix}runs")
                gate.resume()
                assertEquals(stale + 1, takeover.await().epoch)
                val _ = listOf(append, finish).awaitAll()
            }

            assertEquals(Journal(header("run"), stale + 1, emptyList(), null), store.read("run"))
        }

    /** A data source whose first commit waits, transaction still open, until the test resumes it. */
    private class PausedCommits(
        private val delegate: DataSource,
    ) : DataSource by delegate {
        private val paused = CountDownLatch(1)
        private val resumed = CountDownLatch(1)

        fun awaitPaused() = check(paused.await(LATCH_SECONDS, TimeUnit.SECONDS)) { "No commit paused" }

        fun resume() = resumed.countDown()

        override fun getConnection(): Connection =
            intercepting(delegate.connection) { connection ->
                paused.countDown()
                check(resumed.await(LATCH_SECONDS, TimeUnit.SECONDS)) { "The commit was never resumed" }
                connection.commit()
            }
    }

    /**
     * A data source whose commits fail: before committing, or after committing, as when the reply to a commit is
     * lost.
     */
    private class FailingCommits(
        private val delegate: DataSource,
        private val commitFirst: Boolean,
    ) : DataSource by delegate {
        override fun getConnection(): Connection =
            intercepting(delegate.connection) { connection ->
                if (commitFirst) {
                    connection.commit()
                }
                throw SQLException("commit failed", "08006")
            }
    }

    private companion object {
        const val ROUNDS = 40
        const val CALLS = 3
        const val QUERY_CANCELED = "57014"
        const val POLLS = 200
        const val POLL_INTERVAL_MS = 25L
        const val LATCH_SECONDS = 20L

        /** [connection], with `commit()` replaced by [commit]. */
        fun intercepting(
            connection: Connection,
            commit: (Connection) -> Unit,
        ): Connection =
            Proxy.newProxyInstance(JdbcJournalStoreTest::class.java.classLoader, arrayOf(Connection::class.java)) {
                _,
                method,
                args,
                ->
                if (method.name == "commit") {
                    commit(connection)
                    null
                } else {
                    try {
                        method.invoke(connection, *args.orEmpty())
                    } catch (e: InvocationTargetException) {
                        throw e.targetException
                    }
                }
            } as Connection
    }
}
