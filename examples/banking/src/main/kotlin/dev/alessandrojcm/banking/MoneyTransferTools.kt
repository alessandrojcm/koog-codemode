package dev.alessandrojcm.banking

import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.validateNotNull
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.durable.IdempotencyStore
import dev.alessandrojcm.codemode.durable.InMemoryIdempotencyStore
import dev.alessandrojcm.codemode.durable.once
import kotlinx.serialization.Serializable
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

private const val DEFAULT_CURRENCY = "EUR"

/**
 * The read-only money-transfer tools, as in Koog's notebook: contact lookup, balance, currency and FX rate, and a
 * ranked candidate list for an ambiguous name. They return [String]s, so a code-mode program reads them as text rather
 * than composing them numerically.
 */
@LLMDescription("Tools for money transfer operations.")
class MoneyTransferTools : ToolSet {
    @LLMDescription(
        "Returns the list of contacts for the given user, one per line as `<id>: <name> <surname> (<phone>)`. " +
            "The user in this demo is always userId=123.",
    )
    @Tool
    fun getContacts(
        @LLMDescription("The unique identifier of the user whose contact list is requested.") userId: Int,
    ): String {
        requireKnownUser(userId)
        return buildString {
            contactList.forEach { contact ->
                appendLine("${contact.id}: ${contact.name} ${contact.surname.orEmpty()} (${contact.phoneNumber})")
            }
        }.trimEnd()
    }

    @LLMDescription("Returns the current balance (demo value).")
    @Tool
    fun getBalance(
        @LLMDescription("The unique identifier of the user.") userId: Int,
    ): String {
        requireKnownUser(userId)
        return "Balance: 200.00 $DEFAULT_CURRENCY"
    }

    @LLMDescription("Returns the default user currency (demo value).")
    @Tool
    fun getDefaultCurrency(
        @LLMDescription("The unique identifier of the user.") userId: Int,
    ): String {
        requireKnownUser(userId)
        return DEFAULT_CURRENCY
    }

    @LLMDescription("Returns a demo FX rate between two ISO currencies (e.g. EUR→USD).")
    @Tool
    fun getExchangeRate(
        @LLMDescription("Base currency (e.g., EUR).") from: String,
        @LLMDescription("Target currency (e.g., USD).") to: String,
    ): String =
        when (from.uppercase() to to.uppercase()) {
            "EUR" to "USD" -> "1.10"
            "EUR" to "GBP" -> "0.86"
            "GBP" to "EUR" -> "1.16"
            "USD" to "EUR" -> "0.90"
            else -> "No information about exchange rate available."
        }

    @LLMDescription(
        "Returns a ranked list of possible recipients for an ambiguous name, one per line as " +
            "`<rank>. <id>: <name> <surname> (<phone>)`. " +
            "The agent should ask the user to pick one and then use the selected contact id.",
    )
    @Tool
    fun chooseRecipient(
        @LLMDescription("An ambiguous or partial contact name.") confusingRecipientName: String,
    ): String {
        val matches =
            contactList.filter { contact ->
                contact.name.contains(confusingRecipientName, ignoreCase = true) ||
                    contact.surname?.contains(confusingRecipientName, ignoreCase = true) == true
            }
        if (matches.isEmpty()) {
            return "No candidates found for '$confusingRecipientName'. Use getContacts and ask the user to choose."
        }
        return matches
            .mapIndexed { index, contact ->
                "${index + 1}. ${contact.id}: ${contact.name} ${contact.surname.orEmpty()} (${contact.phoneNumber})"
            }.joinToString("\n")
    }
}

/** One transfer sent, with the call key of the `sendMoney` call that sent it. */
data class Transfer(
    val callKey: String,
    val senderId: Int,
    val amount: Double,
    val recipientId: Int,
    val purpose: String,
)

/**
 * The payment system behind [SendMoneyTool]: it sends a transfer at most once per call key, through [calls], the
 * library's [IdempotencyStore], so that a repeated call key gets the reply the first call got and a program that makes
 * the call again after a crash sees the same result. In a real system the store is a table keyed by the call key,
 * written in the same transaction as the payment; here both are in process, shared by every agent instance of a
 * session, as they share the journal store.
 */
class Payments(
    private val calls: IdempotencyStore = InMemoryIdempotencyStore(),
) {
    private val sent = ConcurrentLinkedQueue<Transfer>()

    /** Sends [transfer], unless its call key has sent one already; returns the reply of the call that sent it. */
    suspend fun send(
        transfer: Transfer,
        reply: () -> String,
    ): String =
        calls.once(transfer.callKey) {
            sent += transfer
            reply()
        }

    /** The transfers sent so far. */
    val applied: List<Transfer> get() = sent.toList()
}

/**
 * The one effectful transfer tool. In code mode it reads its call key from [ToolCallMetadata] with
 * [CodeModeTool.callKeyOf] and sends the transfer through [payments] at most once per key, so that a durable program
 * run that repeats the call after a crash does not send the money twice.
 *
 * With [keyed] false, for [BankingMode.TOOL_CALLING], the LLM calls it directly and there is no call key: Koog gives a
 * plain tool call no metadata to dedupe on. Then each confirmed call sends a transfer, under a key of its own, as the
 * notebook's `sendMoney` does. Keyed, a call without a call key fails rather than send money without the guarantee.
 *
 * Reading the call key needs a [ToolBase]: Koog's `@Tool` methods and [Tool] subclasses do not receive the call's
 * metadata.
 */
class SendMoneyTool(
    private val payments: Payments,
    private val keyed: Boolean = true,
) : ToolBase<SendMoneyTool.Args, String>(
        typeToken<Args>(),
        typeToken<String>(),
        "sendMoney",
        "Sends money from the user to a contact. If confirmed=false, returns REQUIRES_CONFIRMATION." +
            if (keyed) " The transfer is applied at most once per call, so retrying it after a crash is safe." else "",
    ) {
    /** `sendMoney`'s arguments. */
    @Serializable
    data class Args(
        @property:LLMDescription("Sender user id.")
        val senderId: Int,
        @property:LLMDescription("Amount in sender's default currency.")
        val amount: Double,
        @property:LLMDescription("Recipient contact id.")
        val recipientId: Int,
        @property:LLMDescription("Short purpose/description.")
        val purpose: String,
        @property:LLMDescription("Whether the user already confirmed this transfer.")
        val confirmed: Boolean = false,
    )

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        val recipient = validateNotNull(contactById[args.recipientId]) { "Unknown recipient ${args.recipientId}." }
        val summary =
            "Transfer €%.2f to %s %s (%s) for \"%s\"."
                .format(
                    Locale.ROOT,
                    args.amount,
                    recipient.name,
                    recipient.surname.orEmpty(),
                    recipient.phoneNumber,
                    args.purpose,
                )
        if (!args.confirmed) {
            return "REQUIRES_CONFIRMATION: $summary"
        }
        val callKey =
            if (keyed) {
                checkNotNull(CodeModeTool.callKeyOf(metadata)) {
                    "A keyed sendMoney runs only in a code-mode program, which gives each call a call key"
                }
            } else {
                "unkeyed:${UUID.randomUUID()}"
            }
        val transfer = Transfer(callKey, args.senderId, args.amount, args.recipientId, args.purpose)
        // In a real system the payment API call goes here, inside the once-per-key guard.
        return payments.send(transfer) { "Money was sent. $summary" }
    }
}
