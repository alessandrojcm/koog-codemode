package dev.alessandrojcm.journal.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.alessandrojcm.codemode.jdbc.JdbcJournalStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.testcontainers.DockerClientFactory
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteExisting
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

private const val SESSION = "invoices-test"
private const val RUN_ID = "$SESSION:$RUN_CODE_CALL_ID"

/** The image `docker-compose.yml` runs. */
private const val POSTGRES_IMAGE = "postgres:18-alpine"

/** How long one node may take: a JVM start, the native library and the agent run. */
private const val NODE_TIMEOUT_SECONDS = 120L

/** What a node process did: its exit code and everything it printed. */
private data class NodeRun(
    val exitCode: Int,
    val output: String,
)

/**
 * The example as a user runs it, against PostgreSQL in Docker: node A and node B are separate JVMs running the
 * example's main, one after the other, sharing nothing but the database. Skips without Docker.
 */
class TwoNodeRecoveryTest {
    private var postgres: PostgreSQLContainer? = null

    @AfterTest
    fun tearDown() {
        postgres?.stop()
    }

    @Test
    fun `node B recovers the session node A died in, without repeating its charges`() =
        runTest(timeout = 5.minutes) {
            assumeTrue(DockerClientFactory.instance().isDockerAvailable, "needs Docker")
            val container = PostgreSQLContainer(POSTGRES_IMAGE).also { postgres = it }
            container.start()
            val separator = if ('?' in container.jdbcUrl) '&' else '?'
            val jdbcUrl = "${container.jdbcUrl}${separator}user=${container.username}&password=${container.password}"

            val a = node(NODE_A, jdbcUrl)

            assertEquals(NODE_DIED_EXIT_CODE, a.exitCode, a.output)
            assertTrue("node A dies" in a.output, a.output)
            pool(jdbcUrl).use { pool ->
                // A charged four customers, the last just before dying, and journaled three results.
                val ledger = Ledger(pool, "test").charges()
                assertEquals(INVOICES.take(4), ledger.map { it.customer to it.cents })
                val journal = checkNotNull(JdbcJournalStore(pool).read(RUN_ID))
                assertEquals(1, journal.epoch)
                assertEquals(3, journal.calls.size)
                assertEquals(null, journal.programResultJson)
            }

            val b = node(NODE_B, jdbcUrl)

            assertEquals(0, b.exitCode, b.output)
            assertTrue("< $ANSWER" in b.output, b.output)
            // B restored the agent graph from A's checkpoint, so it only asked the LLM to read the receipts.
            assertTrue("LLM calls on node B: 1" in b.output, b.output)
            // B resumed from A's snapshot, so it made no call for ada or grace; the snapshot or the journal answered
            // alan's. It ran edsger's again with the same call key, and the ledger answered with A's charge.
            val charged = Regex("""charge (\w+) """).findAll(b.output).map { it.groupValues[1] }.toList()
            assertEquals(listOf("edsger", "barbara"), charged)
            assertTrue("edsger 300 -> rcpt-4 (already charged by node A" in b.output, b.output)
            val report =
                checkNotNull(
                    Regex("""epoch 2: resumed from the snapshot after (\d) results; replayed (\d) """).find(b.output),
                ) { b.output }
            val (snapshot, replayed) = report.destructured
            assertEquals(3, snapshot.toInt() + replayed.toInt(), "the snapshot and the journal answered three calls")
            assertTrue(snapshot.toLong() >= SNAPSHOT_BEFORE_CRASH)
            assertTrue("ran 2 live" in b.output, b.output)
            pool(jdbcUrl).use { pool ->
                val ledger = Ledger(pool, "test").charges()
                assertEquals(INVOICES, ledger.map { it.customer to it.cents }, "every invoice charged exactly once")
                assertEquals(listOf("A", "A", "A", "A", "B"), ledger.map { it.chargedBy })
                val journal = checkNotNull(JdbcJournalStore(pool).read(RUN_ID))
                assertEquals(2, journal.epoch)
                assertEquals(5, journal.calls.size)
                assertEquals(
                    """{"type":"success","value":["rcpt-1","rcpt-2","rcpt-3","rcpt-4","rcpt-5"]}""",
                    journal.programResultJson,
                )
            }
        }

    /** Runs the example's main as [name] in a JVM of its own, and waits for it to end. */
    private suspend fun node(
        name: String,
        jdbcUrl: String,
        io: CoroutineDispatcher = Dispatchers.IO,
    ): NodeRun =
        withContext(io) {
            val java =
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElse("java")
            val log = Files.createTempFile("journal-postgres-node-$name", ".log")
            val process =
                ProcessBuilder(
                    java,
                    "--enable-native-access=ALL-UNNAMED",
                    "-cp",
                    System.getProperty("java.class.path"),
                    "dev.alessandrojcm.journal.postgres.MainKt",
                    name,
                    "--session=$SESSION",
                    "--jdbc-url=$jdbcUrl",
                ).redirectErrorStream(true)
                    .redirectOutput(log.toFile())
                    .start()
            val exited = process.waitFor(NODE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!exited) {
                val _ = process.destroyForcibly().waitFor()
            }
            val output = log.readText().also { log.deleteExisting() }
            check(exited) { "node $name did not exit:\n$output" }
            NodeRun(process.exitValue(), output)
        }

    private fun pool(jdbcUrl: String): HikariDataSource =
        HikariDataSource(
            HikariConfig().apply {
                this.jdbcUrl = jdbcUrl
                maximumPoolSize = 2
            },
        )
}
