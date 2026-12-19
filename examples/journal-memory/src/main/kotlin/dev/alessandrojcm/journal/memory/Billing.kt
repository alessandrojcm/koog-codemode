package dev.alessandrojcm.journal.memory

import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.CodeModeTool
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicInteger

/** A charge the [Ledger] has applied, under the idempotency key it was applied with. */
data class Charge(
    val receipt: String,
    val customer: String,
    val cents: Int,
    val idempotencyKey: String,
)

/** What one execution of `charge` did: applied [charge], or found its key already charged ([duplicate]). */
data class ChargeOutcome(
    val charge: Charge,
    val duplicate: Boolean,
)

/**
 * The payment provider, in this process. Like a real provider's idempotency keys, it applies one charge per key and
 * answers a key it has seen with the first charge's receipt. Receipts are numbered in the order charges are applied,
 * so a double charge would show up as an extra receipt.
 */
class Ledger {
    private val lock = Any()
    private val byKey = LinkedHashMap<String, Charge>()

    /** Every charge applied, in order. */
    val charges: List<Charge> get() = synchronized(lock) { byKey.values.toList() }

    /** Charges [customer] [cents] once per [idempotencyKey]. */
    fun charge(
        idempotencyKey: String,
        customer: String,
        cents: Int,
    ): ChargeOutcome =
        synchronized(lock) {
            val earlier = byKey[idempotencyKey]
            if (earlier != null) {
                ChargeOutcome(earlier, duplicate = true)
            } else {
                val charge = Charge("rcpt-${byKey.size + 1}", customer, cents, idempotencyKey)
                byKey[idempotencyKey] = charge
                ChargeOutcome(charge, duplicate = false)
            }
        }
}

/**
 * The `charge` tool. In a code-mode program it passes each call's call key to the [ledger] as the idempotency key: a
 * durable program run keeps a call's key the same when a recovery makes the call again, so the call in flight at a
 * crash is charged once.
 *
 * With [keyed] false, for [BillingMode.TOOL_CALLING], the LLM calls it itself and a call has no such key: Koog gives
 * the tool empty metadata, not even the LLM's tool call id (which a retried conversation would draw anew anyway). So
 * each of those executions gets a key of its own, and the ledger applies every one of them, as a plain tool's charge
 * would. Keyed, a call without a call key fails rather than charge without the guarantee.
 *
 * Reading the call key needs a [ToolBase]: Koog's other tool kinds don't receive the call's metadata.
 *
 * @param ledger the payment provider.
 * @param keyed whether calls must carry a code-mode call key; false only for plain tool calling.
 * @param afterCharge runs after the ledger has answered and before the program gets the receipt; the example crashes
 *   here, the worst moment: the customer is charged, and the journal doesn't know.
 */
class ChargeTool(
    private val ledger: Ledger,
    private val keyed: Boolean = true,
    private val afterCharge: suspend (ChargeOutcome) -> Unit = {},
) : ToolBase<ChargeTool.Args, String>(
        typeToken<Args>(),
        typeToken<String>(),
        "charge",
        "Charges a customer and returns the receipt id.",
    ) {
    private val unkeyedCalls = AtomicInteger()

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
        val key =
            if (keyed) {
                checkNotNull(CodeModeTool.callKeyOf(metadata)) {
                    "A keyed charge runs only in a code-mode program, which gives each call a call key"
                }
            } else {
                "$UNKEYED_PREFIX${unkeyedCalls.incrementAndGet()}"
            }
        val outcome = ledger.charge(key, args.customer, args.cents)
        afterCharge(outcome)
        return outcome.charge.receipt
    }

    private companion object {
        /** The start of the key of a call made outside a code-mode program, which has no call key. */
        const val UNKEYED_PREFIX = "unkeyed-"
    }
}

/**
 * What the [charges] a ledger applied did to the [invoices]: the comparison's correctness check, the same for both
 * modes. Correct when every invoice's customer was charged exactly once, for the invoice's amount.
 *
 * @property charges the ledger's charges.
 * @property invoices the invoices billed: customer and amount in cents.
 */
class LedgerAudit(
    val charges: List<Charge>,
    val invoices: List<Pair<String, Int>> = INVOICES,
) {
    private val byCustomer: Map<String, List<Charge>> = charges.groupBy { it.customer }

    /** Customers charged more than once, with how many times. */
    val chargedMoreThanOnce: Map<String, Int> =
        byCustomer.filterValues { it.size > 1 }.mapValues { it.value.size }

    /** Customers with an invoice who weren't charged. */
    val missed: List<String> = invoices.map { it.first }.filter { it !in byCustomer }

    /** Charges for a customer without an invoice, or for another amount than the invoice's. */
    val unexpected: List<Charge> = charges.filter { it.customer to it.cents !in invoices }

    /** Whether every invoice was charged exactly once and nothing else was charged. */
    val chargedExactlyOnce: Boolean
        get() = chargedMoreThanOnce.isEmpty() && missed.isEmpty() && unexpected.isEmpty()

    /** One line on the ledger, naming what went wrong, if anything. */
    fun describe(): String =
        buildString {
            append("ledger: ${charges.size} charges for ${invoices.size} invoices")
            if (chargedMoreThanOnce.isNotEmpty()) {
                append("; charged more than once: ")
                append(chargedMoreThanOnce.entries.joinToString { (customer, times) -> "$customer x$times" })
            }
            if (missed.isNotEmpty()) append("; not charged: ${missed.joinToString()}")
            if (unexpected.isNotEmpty()) {
                append("; unexpected: ${unexpected.joinToString { "${it.customer} ${it.cents}" }}")
            }
        }
}
