package dev.alessandrojcm.banking

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import java.util.Locale

/**
 * The transaction-analysis tools as Koog's notebook gives them to a tool-calling LLM, for [BankingMode.TOOL_CALLING]:
 * `getTransactions` returns the matching transactions as text, one per line, and `sumArray` sums the comma-separated
 * amounts the LLM copies out of it. Code mode uses [TransactionAnalysisTools] instead, whose values a program sums
 * itself.
 *
 * As in the notebook, bad arguments come back as messages for the LLM to read, not as failures.
 */
@LLMDescription("Tools for analyzing transaction history")
class NotebookTransactionAnalysisTools : ToolSet {
    @LLMDescription(
        "Retrieves transactions filtered by userId, category, start date, and end date. " +
            "All parameters are optional. If no parameters are provided, all transactions are returned. " +
            "Dates should be in the format YYYY-MM-DD.",
    )
    @Tool
    fun getTransactions(
        @LLMDescription("The ID of the user whose transactions to retrieve.")
        userId: String? = null,
        @LLMDescription("The category to filter transactions by (e.g., 'Food & Dining').")
        category: String? = null,
        @LLMDescription("The start date to filter transactions by, in the format YYYY-MM-DD.")
        startDate: String? = null,
        @LLMDescription("The end date to filter transactions by, in the format YYYY-MM-DD.")
        endDate: String? = null,
    ): String {
        val resolved = category?.let(TransactionCategory::fromTitle)
        val matches =
            sampleTransactions.filter { txn ->
                (resolved == null || txn.category == resolved) &&
                    (startDate == null || txn.date >= startDate) &&
                    (endDate == null || txn.date <= endDate)
            }
        return when {
            userId != null && userId != "$USER_ID" -> {
                "No transactions found for user $userId."
            }

            category != null && resolved == null -> {
                "Invalid category: $category. Available: ${TransactionCategory.availableTitles()}"
            }

            matches.isEmpty() -> {
                "No transactions found matching the specified criteria."
            }

            else -> {
                matches.joinToString("\n") { txn ->
                    "${txn.date}: ${txn.merchant} - $${txn.amount} (${txn.category.title})"
                }
            }
        }
    }

    @LLMDescription("Calculates the sum of an array of double numbers.")
    @Tool
    fun sumArray(
        @LLMDescription("Comma-separated list of double numbers to sum (e.g., '1.5,2.3,4.7').")
        numbers: String,
    ): String {
        val sum = numbers.split(",").mapNotNull { it.trim().toDoubleOrNull() }.sum()
        return "Sum: $%.2f".format(Locale.ROOT, sum)
    }
}
