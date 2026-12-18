package dev.alessandrojcm.journal.postgres

import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.CodeModeTool
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

/** A charge the [Ledger] has applied, under the idempotency key it was applied with, by the node [chargedBy]. */
data class Charge(
    val receipt: String,
    val customer: String,
    val cents: Int,
    val idempotencyKey: String,
    val chargedBy: String,
)

/** What one execution of `charge` did: applied [charge], or found its key already charged ([duplicate]). */
data class ChargeOutcome(
    val charge: Charge,
    val duplicate: Boolean,
)

/**
 * The payment provider, as a table in the example's PostgreSQL, so that it outlives the node that dies. Like a real
 * provider's idempotency keys, it applies one charge per key and answers a key it has seen with the first charge.
 * Receipts are numbered in the order charges are applied, so a double charge would show up as an extra receipt.
 *
 * @param dataSource the example's database.
 * @param node the node charging, recorded with each charge.
 * @param io where the ledger's blocking JDBC calls run.
 */
class Ledger(
    private val dataSource: DataSource,
    private val node: String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** Creates the ledger's table if it doesn't exist. */
    suspend fun create(): Unit =
        withConnection {
            it.createStatement().use { statement ->
                val _ =
                    statement.execute(
                        """
                        CREATE TABLE IF NOT EXISTS $TABLE (
                            receipt BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                            idempotency_key TEXT NOT NULL UNIQUE,
                            customer TEXT NOT NULL,
                            cents INTEGER NOT NULL,
                            charged_by TEXT NOT NULL
                        )
                        """.trimIndent(),
                    )
            }
        }

    /** Every charge applied, in order. */
    suspend fun charges(): List<Charge> =
        withConnection {
            it.prepareStatement("SELECT $COLUMNS FROM $TABLE ORDER BY receipt").use { select ->
                select.executeQuery().use { rows ->
                    generateSequence { if (rows.next()) rows.charge() else null }.toList()
                }
            }
        }

    /** Charges [customer] [cents] once per [idempotencyKey]. */
    suspend fun charge(
        idempotencyKey: String,
        customer: String,
        cents: Int,
    ): ChargeOutcome =
        withConnection { connection ->
            // Look first, so that a repeat doesn't use up a receipt number; a concurrent insert of the same key is
            // still caught by the unique key, and then read.
            connection.find(idempotencyKey)?.let { return@withConnection ChargeOutcome(it, duplicate = true) }
            val inserted =
                connection
                    .prepareStatement(
                        "INSERT INTO $TABLE (idempotency_key, customer, cents, charged_by) VALUES (?, ?, ?, ?) " +
                            "ON CONFLICT (idempotency_key) DO NOTHING RETURNING $COLUMNS",
                    ).use { insert ->
                        insert.setString(1, idempotencyKey)
                        insert.setString(2, customer)
                        insert.setInt(3, cents)
                        insert.setString(4, node)
                        insert.executeQuery().use { rows -> if (rows.next()) rows.charge() else null }
                    }
            inserted?.let { ChargeOutcome(it, duplicate = false) }
                ?: ChargeOutcome(checkNotNull(connection.find(idempotencyKey)), duplicate = true)
        }

    private fun Connection.find(idempotencyKey: String): Charge? =
        prepareStatement("SELECT $COLUMNS FROM $TABLE WHERE idempotency_key = ?").use { select ->
            select.setString(1, idempotencyKey)
            select.executeQuery().use { rows -> if (rows.next()) rows.charge() else null }
        }

    private fun ResultSet.charge(): Charge =
        Charge(
            "rcpt-${getLong("receipt")}",
            getString("customer"),
            getInt("cents"),
            getString("idempotency_key"),
            getString("charged_by"),
        )

    private suspend fun <T> withConnection(block: (Connection) -> T): T =
        withContext(io) { dataSource.connection.use(block) }

    private companion object {
        const val TABLE = "example_charges"
        const val COLUMNS = "receipt, customer, cents, idempotency_key, charged_by"
    }
}

/**
 * The `charge` tool. It passes each call's call key to the [ledger] as the idempotency key: a durable program run keeps
 * a call's key the same when a recovery makes the call again, on this node or another, so the call in flight when a
 * node dies is charged once.
 *
 * Reading the call key needs a [ToolBase]: Koog's other tool kinds don't receive the call's metadata.
 *
 * @param ledger the payment provider.
 * @param afterCharge runs after the ledger has answered and before the program gets the receipt; node A dies here,
 *   the worst moment: the customer is charged, and the journal doesn't know.
 */
class ChargeTool(
    private val ledger: Ledger,
    private val afterCharge: suspend (ChargeOutcome) -> Unit = {},
) : ToolBase<ChargeTool.Args, String>(
        typeToken<Args>(),
        typeToken<String>(),
        "charge",
        "Charges a customer and returns the receipt id.",
    ) {
    /** `charge`'s arguments. */
    @Serializable
    data class Args(
        @property:LLMDescription("The customer to charge.")
        val customer: String,
        @property:LLMDescription("The amount, in cents.")
        val cents: Int,
    )

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        val callKey =
            checkNotNull(metadata[CodeModeTool.CALL_KEY] as? String) {
                "charge runs only in a code-mode program, which gives each call a call key"
            }
        val outcome = ledger.charge(callKey, args.customer, args.cents)
        afterCharge(outcome)
        return outcome.charge.receipt
    }
}
