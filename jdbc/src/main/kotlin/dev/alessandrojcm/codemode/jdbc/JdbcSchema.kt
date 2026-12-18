package dev.alessandrojcm.codemode.jdbc

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import javax.sql.DataSource

/**
 * The PostgreSQL tables [JdbcJournalStore] and [JdbcSnapshotStore] keep their data in, named by a table prefix:
 *
 * - `<prefix>runs`: one row per program run, keyed by run id: the journal's header, the run's current epoch, and its
 *   output once it has finished (`NULL` until then), as a JSON string literal (see [JdbcJournalStore]).
 * - `<prefix>records`: the journal's records, keyed by `(run_id, seq)`, with `(run_id, call_id)` unique too, so a
 *   journal can hold neither two records with one place in delivery order nor two records of one call.
 * - `<prefix>snapshots`: at most one snapshot per `(run_id, build)`.
 *
 * Create them with [create] at startup, or run [ddl] (the same statements) from your own migrations. The classpath
 * resource [RESOURCE] holds [ddl] for [DEFAULT_TABLE_PREFIX] as a SQL script.
 *
 * A prefix is a table-name prefix, optionally qualified by a schema: `codemode_`, `app.codemode_` or `app.` (tables
 * `app.runs`, …). It is used in SQL unquoted, so PostgreSQL folds it to lower case. Anything else is rejected with
 * [IllegalArgumentException], so a prefix can never inject SQL.
 */
public object JdbcSchema {
    /** The table prefix both stores use unless told otherwise. */
    public const val DEFAULT_TABLE_PREFIX: String = "codemode_"

    /** The classpath resource holding [ddl] for [DEFAULT_TABLE_PREFIX], one statement per `;`. */
    public const val RESOURCE: String = "dev/alessandrojcm/codemode/jdbc/schema.sql"

    /**
     * The statements that create the tables for [tablePrefix], in order. Each is idempotent (`CREATE TABLE IF NOT
     * EXISTS`); the only one that alters a table that exists already adds the `code_mode_tool` column to a runs table
     * created before it, if it lacks it. Throws [IllegalArgumentException] for an invalid prefix.
     */
    public fun ddl(tablePrefix: String = DEFAULT_TABLE_PREFIX): List<String> = Tables(tablePrefix).ddl()

    /**
     * Creates the tables for [tablePrefix] in [dataSource]'s database, if they don't exist, in one transaction.
     *
     * Safe to call on every startup and from several nodes at once: the transaction holds a PostgreSQL advisory lock
     * on the prefix, so concurrent calls run one after the other instead of failing on each other's half-created
     * tables. Throws [IllegalArgumentException] for an invalid prefix, and the driver's [java.sql.SQLException] if
     * the database refuses, in which case nothing is created.
     */
    public suspend fun create(
        dataSource: DataSource,
        tablePrefix: String = DEFAULT_TABLE_PREFIX,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        val tables = Tables(tablePrefix)
        dataSource.transaction(dispatcher) { connection ->
            connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtext(?))").use { lock ->
                lock.bind("koog-codemode-schema:${tables.prefix}").executeQuery().close()
            }
            connection.createStatement().use { statement ->
                tables.ddl().forEach { val _ = statement.execute(it) }
            }
        }
    }
}

/** The table names for one prefix, validated. */
internal class Tables(
    val prefix: String,
) {
    init {
        require(PREFIX.matches(prefix)) {
            "Table prefix '$prefix' must be [schema.]prefix, each made of letters, digits and underscores, " +
                "not starting with a digit, with at most $MAX_PREFIX_LENGTH characters after the schema"
        }
    }

    val runs: String = "${prefix}runs"
    val records: String = "${prefix}records"
    val snapshots: String = "${prefix}snapshots"

    fun ddl(): List<String> =
        listOf(
            """
            CREATE TABLE IF NOT EXISTS $runs (
                run_id TEXT PRIMARY KEY,
                program_hash TEXT NOT NULL,
                seed BIGINT NOT NULL,
                start_epoch_ms BIGINT NOT NULL,
                epoch BIGINT NOT NULL,
                output TEXT,
                code_mode_tool TEXT
            )
            """.trimIndent(),
            // Runs tables created before headers named the code-mode tool.
            "ALTER TABLE $runs ADD COLUMN IF NOT EXISTS code_mode_tool TEXT",
            """
            CREATE TABLE IF NOT EXISTS $records (
                run_id TEXT NOT NULL REFERENCES $runs (run_id) ON DELETE CASCADE,
                seq BIGINT NOT NULL,
                call_id BIGINT NOT NULL,
                tool TEXT NOT NULL,
                args_json TEXT NOT NULL,
                outcome TEXT NOT NULL CHECK (outcome IN ('success', 'failure')),
                result TEXT NOT NULL,
                PRIMARY KEY (run_id, seq),
                UNIQUE (run_id, call_id)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS $snapshots (
                run_id TEXT NOT NULL,
                build TEXT NOT NULL,
                delivered BIGINT NOT NULL,
                bytes BYTEA NOT NULL,
                PRIMARY KEY (run_id, build)
            )
            """.trimIndent(),
        )

    private companion object {
        /** PostgreSQL's identifier limit (63) minus the longest table suffix, `snapshots`. */
        const val MAX_PREFIX_LENGTH = 54
        val PREFIX = Regex("""([A-Za-z_][A-Za-z0-9_]{0,62}\.)?([A-Za-z_][A-Za-z0-9_]{0,${MAX_PREFIX_LENGTH - 1}})?""")
    }
}
