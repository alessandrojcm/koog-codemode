package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SnapshotStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import javax.sql.DataSource

/**
 * A [SnapshotStore] in PostgreSQL, through plain JDBC: the `<prefix>snapshots` table (see [JdbcSchema]) keeps one
 * snapshot per program run and build, the one with the most delivered results.
 *
 * Snapshots need no fencing, so this store has none: [put] is one upsert, `INSERT … ON CONFLICT (run_id, build) DO
 * UPDATE … WHERE snapshots.delivered < EXCLUDED.delivered`, which PostgreSQL applies atomically, so concurrent puts
 * from any number of nodes leave the snapshot with the most delivered results. A put with as many delivered results as
 * the stored snapshot keeps the stored one. The table has no foreign key to the journal's tables, so this store works
 * next to any [JournalStore][dev.alessandrojcm.codemode.durable.JournalStore].
 *
 * Each call borrows one connection from [dataSource] for one short transaction on [dispatcher] and commits before it
 * returns. Database failures propagate as the driver's [java.sql.SQLException]; the library treats a failed snapshot
 * operation as a missed speed-up, not an error. Snapshot bytes are stored as `BYTEA`, whose practical limit is 1 GB.
 *
 * @param dataSource where the table is. Use a pool; the store never holds a connection between calls.
 * @param tablePrefix the prefix of the table's name (see [JdbcSchema]).
 * @param dispatcher where the blocking JDBC calls run.
 */
public class JdbcSnapshotStore(
    private val dataSource: DataSource,
    tablePrefix: String = JdbcSchema.DEFAULT_TABLE_PREFIX,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SnapshotStore {
    private val snapshots = Tables(tablePrefix).snapshots

    override suspend fun put(snapshot: ProgramSnapshot): Unit =
        dataSource.transaction(dispatcher) { connection ->
            connection
                .prepareStatement(
                    """
                    INSERT INTO $snapshots AS s (run_id, build, delivered, bytes) VALUES (?, ?, ?, ?)
                    ON CONFLICT (run_id, build) DO UPDATE
                    SET delivered = EXCLUDED.delivered, bytes = EXCLUDED.bytes
                    WHERE s.delivered < EXCLUDED.delivered
                    """.trimIndent(),
                ).use { statement ->
                    val _ =
                        statement
                            .bind(snapshot.runId, snapshot.build, snapshot.delivered, snapshot.bytes)
                            .executeUpdate()
                }
        }

    override suspend fun latest(
        runId: String,
        build: String,
    ): ProgramSnapshot? =
        dataSource.transaction(dispatcher) { connection ->
            connection
                .prepareStatement("SELECT delivered, bytes FROM $snapshots WHERE run_id = ? AND build = ?")
                .use { statement ->
                    statement.bind(runId, build).executeQuery().use { rows ->
                        if (rows.next()) {
                            ProgramSnapshot(runId, build, rows.getLong("delivered"), rows.getBytes("bytes"))
                        } else {
                            null
                        }
                    }
                }
        }

    override suspend fun delete(runId: String): Unit =
        dataSource.transaction(dispatcher) { connection ->
            connection.prepareStatement("DELETE FROM $snapshots WHERE run_id = ?").use { statement ->
                val _ = statement.bind(runId).executeUpdate()
            }
        }
}
