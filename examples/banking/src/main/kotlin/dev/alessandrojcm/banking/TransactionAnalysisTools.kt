package dev.alessandrojcm.banking

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.validateNotNull

/**
 * The transaction-analysis tool. The notebook's version returns a formatted [String], plus a `sumArray` tool that sums
 * comma-separated numbers, so the LLM copies amounts from one tool's text into another's arguments. This one returns
 * the transactions as values: a code-mode program filters and aggregates them itself, so `sumArray` is gone.
 *
 * Bad arguments fail with a `ToolException`, which a program receives as a thrown `Error`, rather than returning an
 * empty list it would sum to zero without noticing.
 */
@LLMDescription("Tools for analyzing transaction history")
class TransactionAnalysisTools : ToolSet {
    @LLMDescription(
        "Retrieves transactions filtered by userId, category, start date, and end date. " +
            "All parameters are optional. If no parameters are provided, all transactions are returned. " +
            "Dates should be in the format YYYY-MM-DD. " +
            "Returns an array of { merchant: string, amount: number, category: string, date: string }, where " +
            "category is the enum name (e.g. FOOD_AND_DINING) and date is YYYY-MM-DD. " +
            "An unknown user or category throws.",
    )
    @Tool
    fun getTransactions(
        @LLMDescription("The ID of the user whose transactions to retrieve.")
        userId: Int? = null,
        @LLMDescription("The category title to filter transactions by (e.g., 'Food & Dining').")
        category: String? = null,
        @LLMDescription("The start date to filter transactions by, in the format YYYY-MM-DD, inclusive.")
        startDate: String? = null,
        @LLMDescription("The end date to filter transactions by, in the format YYYY-MM-DD, inclusive.")
        endDate: String? = null,
    ): List<Transaction> {
        if (userId != null) requireKnownUser(userId)
        val resolved =
            category?.let { title ->
                validateNotNull(TransactionCategory.fromTitle(title)) {
                    "Invalid category: $title. Available: ${TransactionCategory.availableTitles()}"
                }
            }
        return sampleTransactions.filter { txn ->
            (resolved == null || txn.category == resolved) &&
                (startDate == null || txn.date >= startDate) &&
                (endDate == null || txn.date <= endDate)
        }
    }
}
