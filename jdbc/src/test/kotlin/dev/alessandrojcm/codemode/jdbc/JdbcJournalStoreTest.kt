package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * What the JournalStore contracts can't check: failing writes, and the order of statements waiting on each other's
 * locks. The node races are in [JdbcJournalStoreNodesTest].
 */
class JdbcJournalStoreTest {
    private fun header(runId: String): JournalHeader =
        JournalHeader(runId, "hash", 42, Instant.fromEpochMilliseconds(1_700_000_000_000))

    private fun record(
        seq: Long,
        node: String = "node",
    ): RecordedCall = RecordedCall(seq, seq, node, """{"seq":$seq}""", RecordedResult.Returned("$seq"))

    @Test
    fun `a statement timeout mid-write writes nothing and leaves the journal usable`() =
        runTest(timeout = 60.seconds) {
            val prefix = freshTables()
            TestPostgres.pool(size = 2, statementTimeoutMs = 300).use { pool ->
                val store = JdbcJournalStore(pool, prefix)
                val epoch = store.claim(header("run"), epoch = null).epoch
                store.recordCall("run", epoch, record(0))

                lockingRun(prefix, "run") {
                    val appendTimeout = assertFailsWith<SQLException> { store.recordCall("run", epoch, record(1)) }
                    val finishTimeout = assertFailsWith<SQLException> { store.complete("run", epoch, "done") }
                    assertEquals(QUERY_CANCELED, appendTimeout.sqlState)
                    assertEquals(QUERY_CANCELED, finishTimeout.sqlState)
                }

                assertEquals(Journal(header("run"), epoch, listOf(record(0)), null), store.read("run"))
                store.recordCall("run", epoch, record(1))
                store.complete("run", epoch, "done")
                assertEquals(Journal(header("run"), epoch, listOf(record(0), record(1)), "done"), store.read("run"))
            }
        }

    @Test
    fun `a connection lost mid-write writes nothing and leaves the journal usable`() =
        runTest(timeout = 60.seconds) {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch

            lockingRun(prefix, "run") {
                withContext(TestPostgres.threads) {
                    val append = async { assertFailsWith<SQLException> { store.recordCall("run", epoch, record(0)) } }
                    terminateBackendWaitingOn("${prefix}records")
                    val _ = append.await()
                }
            }

            assertEquals(Journal(header("run"), epoch, emptyList(), null), store.read("run"))
            store.recordCall("run", epoch, record(0))
            assertEquals(listOf(record(0)), store.read("run")?.calls)
        }

    @Test
    fun `a failed commit writes nothing`() =
        runTest {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch
            val failing = JdbcJournalStore(FailingCommits(TestPostgres.shared, commitFirst = false), prefix)

            val _ = assertFailsWith<SQLException> { failing.recordCall("run", epoch, record(0)) }
            val _ = assertFailsWith<SQLException> { failing.complete("run", epoch, "done") }

            assertEquals(Journal(header("run"), epoch, emptyList(), null), store.read("run"))
        }

    @Test
    fun `a commit whose reply is lost leaves the whole record, once`() =
        runTest {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch
            val failing = JdbcJournalStore(FailingCommits(TestPostgres.shared, commitFirst = true), prefix)

            val _ = assertFailsWith<SQLException> { failing.recordCall("run", epoch, record(0)) }

            // The write happened: a recovery replays it rather than running the call again.
            val reclaimed = store.claim(header("run"), epoch = null)
            assertEquals(listOf(record(0)), reclaimed.calls)
        }

    @Test
    fun `failure messages and outputs with NUL characters round-trip`() =
        runTest {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch
            val failure = record(0).copy(result = RecordedResult.Threw("bad \u0000 input"))
            store.recordCall("run", epoch, failure)
            store.complete("run", epoch, "out\u0000put")

            val journal = checkNotNull(store.read("run"))
            assertEquals(listOf(failure), journal.calls)
            assertEquals("out\u0000put", journal.programResultJson)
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
            val epoch = store.claim(header("run"), epoch = null).epoch
            val message = """say "hi""""
            val output = "line one\nline two"
            store.recordCall("run", epoch, record(0).copy(result = RecordedResult.Threw(message)))
            store.complete("run", epoch, output)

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
    fun `a finished run reads back with its output, whether or not it recorded calls`() =
        runTest {
            val store = JdbcJournalStore(TestPostgres.shared, freshTables())
            val calls = listOf(record(0), record(1), record(2))
            val epoch = store.claim(header("calls"), epoch = null).epoch
            calls.forEach { store.recordCall("calls", epoch, it) }
            store.complete("calls", epoch, "done")
            store.complete("none", store.claim(header("none"), epoch = null).epoch, "nothing to do")

            assertEquals(Journal(header("calls"), epoch, calls, "done"), store.read("calls"))
            assertEquals(Journal(header("none"), epoch, emptyList(), "nothing to do"), store.read("none"))
        }

    @Test
    fun `stores with different prefixes keep separate journals`() =
        runTest {
            val one = JdbcJournalStore(TestPostgres.shared, freshTables())
            val two = JdbcJournalStore(TestPostgres.shared, freshTables())

            val _ = one.claim(header("run"), epoch = null)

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
    fun `a claim from another node waits for an append in flight and returns its record`() =
        runTest(timeout = 60.seconds) {
            val prefix = freshTables()
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch
            val gate = PausedCommits(TestPostgres.shared)
            val owner = JdbcJournalStore(gate, prefix)

            val takenOver =
                withContext(TestPostgres.threads) {
                    val append = async { owner.recordCall("run", epoch, record(0)) }
                    gate.awaitPaused()
                    val takeover = async { store.claim(header("run"), epoch = null) }
                    val _ = awaitBackendWaitingOn("${prefix}runs")
                    gate.resume()
                    append.await()
                    takeover.await()
                }

            assertEquals(Journal(header("run"), epoch + 1, listOf(record(0)), null), takenOver)
        }

    @Test
    fun `an append queued behind another node's claim is fenced out and writes nothing`() =
        runTest(timeout = 60.seconds) {
            appendBehindClaim(TestPostgres.shared)
        }

    @Test
    fun `an append queued behind a claim is fenced out though the pool defaults to serializable`() =
        runTest(timeout = 60.seconds) {
            // At SERIALIZABLE the queued writes would fail with a serialization error instead of rechecking the epoch.
            TestPostgres.pool(isolation = "TRANSACTION_SERIALIZABLE").use { pool ->
                appendBehindClaim(pool)

                pool.connection.use { assertEquals(Connection.TRANSACTION_SERIALIZABLE, it.transactionIsolation) }
            }
        }

    /** Queues a stale owner's writes behind another node's claim, both through [pool]. */
    private suspend fun appendBehindClaim(pool: DataSource) {
        val prefix = freshTables()
        val store = JdbcJournalStore(pool, prefix)
        val stale = store.claim(header("run"), epoch = null).epoch
        val gate = PausedCommits(pool)
        val newOwner = JdbcJournalStore(gate, prefix)

        withContext(TestPostgres.threads) {
            val takeover = async { newOwner.claim(header("run"), epoch = null) }
            gate.awaitPaused()
            val append = async { assertFailsWith<FencedOutException> { store.recordCall("run", stale, record(0)) } }
            val finish = async { assertFailsWith<FencedOutException> { store.complete("run", stale, "done") } }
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
