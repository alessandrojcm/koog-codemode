package dev.alessandrojcm.codemode.jdbc

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.time.Instant

/**
 * A [JournalStore] in PostgreSQL, through plain JDBC: the journals of durable program runs, shared by every node that
 * points a store at the same database and [tablePrefix]. It meets the whole `JournalStore` contract, including calls
 * for one run id from several JVMs at once.
 *
 * The tables must exist: create them with [JdbcSchema.create] or your own migrations ([JdbcSchema.ddl]). Each call
 * borrows one connection from [dataSource] for one short transaction and runs on [dispatcher], since JDBC blocks;
 * pass a dispatcher limited to the pool's size to queue calls in coroutines instead of in the pool. Cancelling a call
 * doesn't interrupt its transaction, which commits or rolls back as a whole; the call then throws
 * `CancellationException` whether or not its write happened, as with a lost reply (see Durability).
 *
 * ## Fencing
 *
 * A run's epoch lives in its `<prefix>runs` row, and every write locks that row first:
 * - [claim] upserts the row: `INSERT … ON CONFLICT (run_id) DO UPDATE SET epoch = runs.epoch + 1`, or, with an
 *   explicit epoch, `SET epoch = EXCLUDED.epoch WHERE runs.epoch < EXCLUDED.epoch`. It then reads the records in the
 *   same transaction, while it holds the row lock, so no append can slip in between.
 * - [recordCall] inserts the record from a CTE that locks the run row only if the epoch is current and the run has not
 *   finished: `WITH owner AS (SELECT … WHERE run_id = ? AND epoch = ? AND output IS NULL FOR UPDATE) INSERT … SELECT
 *   … FROM owner`. No row, no insert.
 * - [complete] is `UPDATE … SET output = ? WHERE run_id = ? AND epoch = ? AND output IS NULL`.
 * - [delete] is `DELETE … WHERE run_id = ? AND output IS NOT NULL`; the records go with the run row (`ON DELETE
 *   CASCADE`). A finished run takes no more writes, so no owner can race it. [deleteFinishedBefore] is one such `DELETE
 *   … RETURNING run_id` for every run of a prefix that finished and started before the cutoff.
 *
 * [listRunIds] and [deleteFinishedBefore] compare the prefix with `starts_with(run_id, ?)` (PostgreSQL 11 or later),
 * which treats no character as a wildcard. They scan the runs table: they are for operators, not for a hot path.
 *
 * At READ COMMITTED, which the store sets for its own transactions whatever the pool's default, a statement that waits
 * on a row lock rechecks its `WHERE` against the row as the other transaction committed it. So a [recordCall] or
 * [complete] that queues behind a claim sees the new epoch and writes nothing, and a claim that queues behind a
 * [recordCall] returns the recorded call. When a write matches no row, the store reads the row to tell a fenced-out
 * owner ([FencedOutException]) from a run never claimed ([IllegalStateException]).
 *
 * ## Durability
 *
 * Each call commits before it returns, so a write is as durable as the server's `synchronous_commit` makes a commit:
 * with the default, `on`, it is on disk. Don't turn it off for these tables, or a crash can lose a result the program
 * already received. If the connection fails after the commit but before the reply, the call throws although the
 * write happened, which the contract allows: the record is replayed.
 *
 * ## Errors
 *
 * As the [JournalStore] contract says, plus: an append is rejected with [IllegalStateException] when the journal
 * already holds a call with its delivery index or call index; and any other database failure, including a statement
 * timeout or a lost connection, propagates as the driver's [SQLException], with nothing written.
 *
 * ## Text encoding
 *
 * PostgreSQL's `TEXT` cannot hold the NUL character (U+0000), which a program's output or a tool's failure message may
 * contain. Those two values are therefore stored as JSON string literals (`"36"`, `"bad \u0000 input"`); read them as
 * text in SQL with `output::json #>> '{}'`. Arguments and successful results are JSON already, which escapes NUL, so
 * they are stored as they are.
 *
 * @param dataSource where the tables are. Use a pool; the store never holds a connection between calls.
 * @param tablePrefix the prefix of the tables' names (see [JdbcSchema]).
 * @param dispatcher where the blocking JDBC calls run.
 */
public class JdbcJournalStore(
    private val dataSource: DataSource,
    tablePrefix: String = JdbcSchema.DEFAULT_TABLE_PREFIX,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : JournalStore {
    private val tables = Tables(tablePrefix)
    private val runs = tables.runs
    private val records = tables.records

    override suspend fun claim(
        header: JournalHeader,
        epoch: Long?,
    ): Journal =
        dataSource.transaction(dispatcher) { connection ->
            val claimed =
                if (epoch == null) {
                    connection.upsert(header, epoch = 1, onConflict = "SET epoch = r.epoch + 1")
                } else {
                    epoch > 0 &&
                        connection.upsert(
                            header,
                            epoch,
                            onConflict = "SET epoch = EXCLUDED.epoch WHERE r.epoch < EXCLUDED.epoch",
                        )
                }
            if (!claimed) {
                val current = connection.state(header.runId)?.epoch ?: 0
                throw FencedOutException(header.runId, epoch ?: 0, "the run is already at epoch $current")
            }
            checkNotNull(connection.journal(header.runId)) { "Program run ${header.runId} vanished while claimed" }
        }

    override suspend fun recordCall(
        runId: String,
        epoch: Long,
        call: RecordedCall,
    ): Unit =
        dataSource.transaction(dispatcher) { connection ->
            val (outcome, result) = call.result.encode()
            val inserted =
                try {
                    connection
                        .prepareStatement(
                            """
                            WITH owner AS (
                                SELECT run_id FROM $runs
                                WHERE run_id = ? AND epoch = ? AND output IS NULL
                                FOR UPDATE
                            )
                            INSERT INTO $records (run_id, seq, call_id, tool, args_json, outcome, result)
                            SELECT run_id, ?, ?, ?, ?, ?, ? FROM owner
                            """.trimIndent(),
                        ).use { statement ->
                            statement
                                .bind(
                                    runId,
                                    epoch,
                                    call.deliveryIndex,
                                    call.callIndex,
                                    call.tool,
                                    call.argumentsJson,
                                    outcome,
                                    result,
                                ).executeUpdate()
                        }
                } catch (e: SQLException) {
                    if (e.sqlState == UNIQUE_VIOLATION) {
                        throw IllegalStateException(
                            "Program run $runId already has a record with seq ${call.deliveryIndex} or call id " +
                                "${call.callIndex}",
                            e,
                        )
                    }
                    throw e
                }
            if (inserted == 0) {
                connection.notWritable(runId, epoch)
            }
        }

    override suspend fun complete(
        runId: String,
        epoch: Long,
        programResultJson: String,
    ): Unit =
        dataSource.transaction(dispatcher) { connection ->
            val updated =
                connection
                    .prepareStatement(
                        "UPDATE $runs SET output = ? WHERE run_id = ? AND epoch = ? AND output IS NULL",
                    ).use { it.bind(encodeText(programResultJson), runId, epoch).executeUpdate() }
            if (updated == 0) {
                connection.notWritable(runId, epoch)
            }
        }

    override suspend fun read(runId: String): Journal? =
        dataSource.transaction(dispatcher) { connection -> connection.journal(runId) }

    override suspend fun listRunIds(prefix: String): List<String> =
        dataSource.transaction(dispatcher) { connection ->
            connection.prepareStatement("SELECT run_id FROM $runs WHERE starts_with(run_id, ?)").use { statement ->
                statement.bind(prefix).executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.getString("run_id")) }
                }
            }
        }

    override suspend fun delete(runId: String): Boolean =
        dataSource.transaction(dispatcher) { connection ->
            val deleted =
                connection
                    .prepareStatement("DELETE FROM $runs WHERE run_id = ? AND output IS NOT NULL")
                    .use { it.bind(runId).executeUpdate() }
            when {
                deleted == 1 -> true
                connection.state(runId) == null -> false
                else -> error("Program run $runId has not finished; abandon it before deleting it")
            }
        }

    override suspend fun deleteFinishedBefore(
        prefix: String,
        startedBefore: Instant,
    ): List<String> =
        dataSource.transaction(dispatcher) { connection ->
            connection
                .prepareStatement(
                    "DELETE FROM $runs WHERE starts_with(run_id, ?) AND output IS NOT NULL AND start_epoch_ms < ? " +
                        "RETURNING run_id",
                ).use { statement ->
                    statement.bind(prefix, startedBefore.toEpochMilliseconds()).executeQuery().use { rows ->
                        buildList { while (rows.next()) add(rows.getString("run_id")) }
                    }
                }
        }

    /** Inserts [header]'s run at [epoch], or applies [onConflict] (`r` is the existing row). True if a row changed. */
    private fun Connection.upsert(
        header: JournalHeader,
        epoch: Long,
        onConflict: String,
    ): Boolean =
        prepareStatement(
            """
            INSERT INTO $runs AS r (run_id, program_hash, seed, start_epoch_ms, code_mode_tool, epoch)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (run_id) DO UPDATE $onConflict
            """.trimIndent(),
        ).use { statement ->
            statement
                .bind(
                    header.runId,
                    header.programHash,
                    header.randomSeed,
                    header.startedAt.toEpochMilliseconds(),
                    header.codeModeToolName,
                    epoch,
                ).executeUpdate() == 1
        }

    /** Why a conditional write to [runId] at [epoch] matched no row; always throws. */
    private fun Connection.notWritable(
        runId: String,
        epoch: Long,
    ): Nothing {
        val state = checkNotNull(state(runId)) { "Program run $runId was never claimed" }
        val reason = if (state.finished) "the run has finished" else "the run is at epoch ${state.epoch}"
        throw FencedOutException(runId, epoch, reason)
    }

    private class RunState(
        val epoch: Long,
        val finished: Boolean,
    )

    private fun Connection.state(runId: String): RunState? =
        prepareStatement("SELECT epoch, output IS NOT NULL AS finished FROM $runs WHERE run_id = ?").use { statement ->
            statement.bind(runId).executeQuery().use { rows ->
                if (rows.next()) RunState(rows.getLong("epoch"), rows.getBoolean("finished")) else null
            }
        }

    /**
     * [runId]'s journal, read in one statement so it is one consistent snapshot. Only the first row carries the run's
     * output, which may be large: the join would repeat it for every record.
     */
    private fun Connection.journal(runId: String): Journal? =
        prepareStatement(
            """
            SELECT r.program_hash, r.seed, r.start_epoch_ms, r.code_mode_tool, r.epoch,
                   CASE WHEN row_number() OVER (ORDER BY c.seq) = 1 THEN r.output END AS output,
                   c.seq, c.call_id, c.tool, c.args_json, c.outcome, c.result
            FROM $runs r LEFT JOIN $records c ON c.run_id = r.run_id
            WHERE r.run_id = ?
            ORDER BY c.seq
            """.trimIndent(),
        ).use { statement ->
            statement.bind(runId).executeQuery().use { rows -> rows.toJournal(runId) }
        }

    private fun ResultSet.toJournal(runId: String): Journal? {
        if (!next()) {
            return null
        }
        val header =
            JournalHeader(
                runId,
                getString("program_hash"),
                getLong("seed"),
                Instant.fromEpochMilliseconds(getLong("start_epoch_ms")),
                getString("code_mode_tool"),
            )
        val epoch = getLong("epoch")
        val output: String? = getString("output")?.let(::decodeText)
        val journalRecords = mutableListOf<RecordedCall>()
        do {
            val seq = getLong("seq")
            if (!wasNull()) {
                journalRecords +=
                    RecordedCall(
                        callIndex = getLong("call_id"),
                        deliveryIndex = seq,
                        tool = getString("tool"),
                        argumentsJson = getString("args_json"),
                        result = decode(getString("outcome"), getString("result")),
                    )
            }
        } while (next())
        return Journal(header, epoch, journalRecords, output)
    }

    private companion object {
        const val SUCCESS = "success"
        const val FAILURE = "failure"

        fun RecordedResult.encode(): Pair<String, String> =
            when (this) {
                is RecordedResult.Returned -> SUCCESS to json
                is RecordedResult.Threw -> FAILURE to encodeText(message)
            }

        fun decode(
            outcome: String,
            result: String,
        ): RecordedResult =
            when (outcome) {
                SUCCESS -> RecordedResult.Returned(result)
                FAILURE -> RecordedResult.Threw(decodeText(result))
                else -> error("Unknown journal record outcome '$outcome'")
            }

        /** [text] as a JSON string literal: JSON escapes NUL, so it fits in `TEXT`. */
        fun encodeText(text: String): String = JsonPrimitive(text).toString()

        /** The text [encodeText] stored as [stored]. */
        fun decodeText(stored: String): String = Json.parseToJsonElement(stored).jsonPrimitive.content
    }
}
