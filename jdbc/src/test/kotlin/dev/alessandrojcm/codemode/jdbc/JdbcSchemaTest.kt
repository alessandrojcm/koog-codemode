package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.JournalHeader
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class JdbcSchemaTest {
    private fun tablesWith(prefix: String): Set<String> =
        TestPostgres.withConnection { connection ->
            connection
                .prepareStatement(
                    "SELECT table_schema || '.' || table_name FROM information_schema.tables WHERE table_name LIKE ?",
                ).use { statement ->
                    // `_` is a LIKE wildcard: t1_ would match t10_runs too.
                    statement.setString(1, "${prefix.substringAfter('.').replace("_", "\\_")}%")
                    statement.executeQuery().use { rows ->
                        buildSet {
                            while (rows.next()) {
                                add(rows.getString(1))
                            }
                        }
                    }
                }
        }

    @Test
    fun `the schema resource holds the DDL for the default prefix`() {
        val resource =
            checkNotNull(javaClass.classLoader.getResource(JdbcSchema.RESOURCE)) { "Missing ${JdbcSchema.RESOURCE}" }
        val statements =
            resource
                .readText()
                .lines()
                .filterNot { it.startsWith("--") }
                .joinToString("\n")
                .split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }

        assertEquals(JdbcSchema.ddl(), statements)
    }

    @Test
    fun `create is idempotent, also from several nodes at once`() =
        runTest {
            val prefix = TestPostgres.freshPrefix()

            withContext(TestPostgres.threads) {
                List(8) { async { JdbcSchema.create(TestPostgres.shared, prefix) } }.awaitAll()
            }
            JdbcSchema.create(TestPostgres.shared, prefix)

            assertEquals(
                setOf("public.${prefix}runs", "public.${prefix}records", "public.${prefix}snapshots"),
                tablesWith(prefix),
            )
        }

    @Test
    fun `a prefix may name a schema`() =
        runTest {
            val schema = TestPostgres.freshPrefix().trimEnd('_')
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { val _ = it.execute("CREATE SCHEMA $schema") }
            }
            val prefix = "$schema.cm_"

            JdbcSchema.create(TestPostgres.shared, prefix)
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val journal = store.claim(JournalHeader("run", "hash", 1, Instant.fromEpochMilliseconds(2)), epoch = null)

            assertEquals(journal, store.read("run"))
            assertEquals(setOf("$schema.cm_runs", "$schema.cm_records", "$schema.cm_snapshots"), tablesWith(prefix))
        }

    @Test
    fun `create adds the code-mode tool column to a runs table made before it`() =
        runTest {
            val prefix = TestPostgres.freshPrefix()
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { statement ->
                    val _ =
                        statement.execute(
                            "CREATE TABLE ${prefix}runs (run_id TEXT PRIMARY KEY, program_hash TEXT NOT NULL, " +
                                "seed BIGINT NOT NULL, start_epoch_ms BIGINT NOT NULL, epoch BIGINT NOT NULL, " +
                                "output TEXT)",
                        )
                }
            }

            JdbcSchema.create(TestPostgres.shared, prefix)
            val store = JdbcJournalStore(TestPostgres.shared, prefix)
            val journal =
                store
                    .claim(
                        JournalHeader(
                            "run",
                            "hash",
                            1,
                            Instant.fromEpochMilliseconds(2),
                            codeModeToolName = "run_code",
                        ),
                        epoch = null,
                    )

            assertEquals("run_code", checkNotNull(store.read("run")).header.codeModeToolName)
            assertEquals(journal, store.read("run"))
        }

    @Test
    fun `prefixes that are not plain identifiers are rejected`() {
        listOf("x; DROP TABLE y; --", "1abc_", "a-b_", "a.b.c_", "\"q\"_", "a b", "x".repeat(55)).forEach { prefix ->
            val _ = assertFailsWith<IllegalArgumentException>(prefix) { JdbcSchema.ddl(prefix) }
            val _ = assertFailsWith<IllegalArgumentException>(prefix) { JdbcJournalStore(TestPostgres.shared, prefix) }
            val _ = assertFailsWith<IllegalArgumentException>(prefix) { JdbcSnapshotStore(TestPostgres.shared, prefix) }
        }
        listOf("", "codemode_", "app.", "app.codemode_", "_x9_", "x".repeat(54)).forEach { prefix ->
            assertEquals(4, JdbcSchema.ddl(prefix).size, prefix)
        }
    }
}
