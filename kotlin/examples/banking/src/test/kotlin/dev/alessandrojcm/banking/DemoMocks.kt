package dev.alessandrojcm.banking

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.testing.tools.MockExecutorDSLBuilder
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.serialization.typeToken
import dev.alessandrojcm.examples.support.GoModel
import dev.alessandrojcm.examples.support.Price
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicBoolean

// What the mock LLMs of the banking tests say: the demo's two requests, classified, and the programs and tool calls a
// model would make for them.

internal const val TRANSFER_REQUEST = "Send 25 euros to Alice for concert tickets."
internal val TRANSFER = ClassifiedBankRequest(RequestType.Transfer, "Send 25 EUR to Alice for concert tickets")
internal const val TRANSFER_ANSWER = "Sent €25.00 to Alice Smith for concert tickets. Task completed successfully."

internal const val ANALYSIS_REQUEST = "How much have I spent on restaurants this month?"
internal val ANALYSIS = ClassifiedBankRequest(RequestType.Analytics, "Total Food & Dining spending in May 2025")
internal const val ANALYSIS_ANSWER = "You spent $517.64 on restaurants this month. Task completed successfully."

/** What a model would write for [TRANSFER]: resolve the recipient from the contacts, then send once. */
internal val TRANSFER_PROGRAM =
    """
    const contacts = (await tools.getContacts({ userId: 123 })).split("\n")
    const matches = contacts.filter((line) => line.includes("Alice"))
    if (matches.length !== 1) return { candidates: matches }
    const recipientId = Number(matches[0].split(":")[0])
    return await tools.sendMoney({
      senderId: 123, amount: 25, recipientId, purpose: "Concert tickets", confirmed: true,
    })
    """.trimIndent()

/** What a model would write for [ANALYSIS]: one fetch, then the aggregation over all the rows in the program. */
internal val ANALYSIS_PROGRAM =
    """
    const txns = await tools.getTransactions({
      userId: 123, category: "Food & Dining", startDate: "2025-05-01", endDate: "2025-05-31",
    })
    const total = txns.reduce((sum, t) => sum + t.amount, 0)
    const largest = txns.reduce((a, b) => (b.amount > a.amount ? b : a))
    return { count: txns.length, total: total.toFixed(2), largest: largest.merchant }
    """.trimIndent()

/** A mock model, at temperature 0 and free. */
internal val mockLLM =
    GoModel(
        LLModel(
            provider = LLMProvider.OpenAI,
            id = "mock",
            capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
            contextLength = 100_000,
        ),
        LLMParams(temperature = 0.0),
        Price(0.0, 0.0),
    )

/** The classifier's answer for [request], as JSON. */
internal fun classification(request: ClassifiedBankRequest): String =
    """{"requestType":"${request.requestType}","userRequest":"${request.userRequest}"}"""

/**
 * Has the mock classify the first request it is asked to classify as [TRANSFER] and every later one as [ANALYSIS], as
 * an agent running [demoPrompts] in order needs. The classification turn is matched on its schema: Koog's structured
 * request appends the output instructions, which name the fields, as a user message after the request, and the mock
 * matches on the last message, the same for both requests. Koog's mock tries its conditions in order, until one
 * holds, so the first condition holds once.
 */
internal fun MockExecutorDSLBuilder.mockDemoClassifications() {
    val transferClassified = AtomicBoolean()
    mockLLMAnswer(classification(TRANSFER)) onCondition {
        "requestType" in it && transferClassified.compareAndSet(false, true)
    }
    mockLLMAnswer(classification(ANALYSIS)) onCondition { "requestType" in it }
}

/** `getTransactions`'s arguments, as a tool-calling LLM would send them to [NotebookTransactionAnalysisTools]. */
@Serializable
internal data class TransactionsQuery(
    val userId: String,
    val category: String,
    val startDate: String,
    val endDate: String,
)

/** `sumArray`'s arguments. */
@Serializable
internal data class Numbers(
    val numbers: String,
)

/** The arguments a tool-calling LLM sends for [ANALYSIS]. */
internal val RESTAURANTS_IN_MAY = TransactionsQuery("123", "Food & Dining", "2025-05-01", "2025-05-31")

/** The arguments a tool-calling LLM sends for [TRANSFER]: 25 to Alice, confirmed by the request itself. */
internal val SEND_TO_ALICE = SendMoneyTool.Args(USER_ID, 25.0, 100, "Concert tickets", confirmed = true)

/**
 * What Koog's mock needs of a tool to encode a call of it: a [Tool] with the tool's name and an arguments type that
 * serializes as the real tool's do. The agent's own tool runs the call.
 */
internal inline fun <reified A> standIn(name: String): Tool<A, String> =
    object : Tool<A, String>(typeToken<A>(), typeToken<String>(), name, "A stand-in for $name.") {
        override suspend fun execute(args: A): String =
            error("A mock's stand-in for $name doesn't run; put the real tool in the agent's registry")
    }

/**
 * Has the mock do [demoPrompts] by plain tool calling: send the money with one `sendMoney` call, then fetch the
 * restaurant transactions as text, copy their amounts into `sumArray`, and answer with its sum.
 */
internal fun MockExecutorDSLBuilder.mockToolCallingDemo() {
    mockLLMToolCall(standIn<SendMoneyTool.Args>("sendMoney"), SEND_TO_ALICE) onRequestEquals transferTask(TRANSFER)
    mockLLMAnswer(TRANSFER_ANSWER) onRequestContains "Money was sent"
    mockLLMToolCall(standIn<TransactionsQuery>("getTransactions"), RESTAURANTS_IN_MAY) onRequestEquals
        analysisTask(ANALYSIS)
    val amounts =
        sampleTransactions
            .filter { it.category == TransactionCategory.FOOD_AND_DINING }
            .joinToString(",") { "${it.amount}" }
    mockLLMToolCall(standIn<Numbers>("sumArray"), Numbers(amounts)) onRequestContains "Red Lobster"
    mockLLMAnswer(ANALYSIS_ANSWER) onRequestContains "Sum: $517.64"
}
