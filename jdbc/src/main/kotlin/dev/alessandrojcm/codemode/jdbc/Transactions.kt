package dev.alessandrojcm.codemode.jdbc

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.SQLException
import java.sql.Types
import javax.sql.DataSource

/** PostgreSQL's SQLSTATE for a unique or primary key violation. */
internal const val UNIQUE_VIOLATION = "23505"

/**
 * Binds [values] to this statement's parameters, in order: strings, longs, byte arrays, and `null` for a text column.
 * Returns the statement.
 */
internal fun PreparedStatement.bind(vararg values: Any?): PreparedStatement {
    values.forEachIndexed { index, value ->
        val parameter = index + 1
        when (value) {
            null -> setNull(parameter, Types.VARCHAR)
            is String -> setString(parameter, value)
            is Long -> setLong(parameter, value)
            is ByteArray -> setBytes(parameter, value)
            else -> throw IllegalArgumentException("Cannot bind a ${value.javaClass.name}")
        }
    }
    return this
}

/**
 * Runs [block] in a transaction on a connection of its own, on [dispatcher] (JDBC blocks), and commits it.
 *
 * The transaction runs at READ COMMITTED whatever the pool's default, because the stores' fencing relies on how
 * PostgreSQL rechecks a row lock's `WHERE` at that level (see [JdbcJournalStore]). If [block] or the commit throws,
 * the transaction is rolled back and the exception propagates. The connection's auto-commit and isolation are
 * restored before it goes back to the pool.
 */
internal suspend fun <T> DataSource.transaction(
    dispatcher: CoroutineDispatcher,
    block: (Connection) -> T,
): T =
    withContext(dispatcher) {
        connection.use { it.inTransaction(block) }
    }

private fun <T> Connection.inTransaction(block: (Connection) -> T): T {
    val autoCommit = autoCommit
    val isolation = transactionIsolation
    transactionIsolation = Connection.TRANSACTION_READ_COMMITTED
    this.autoCommit = false
    var committed = false
    try {
        val result = block(this)
        commit()
        committed = true
        return result
    } finally {
        if (committed) {
            this.autoCommit = autoCommit
            transactionIsolation = isolation
        } else {
            // The connection may be broken; a failure here must not hide the one that got us here.
            try {
                rollback()
                this.autoCommit = autoCommit
                transactionIsolation = isolation
            } catch (_: SQLException) {
                // Closing the connection discards the transaction anyway.
            }
        }
    }
}
