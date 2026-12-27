package dev.alessandrojcm.banking

import ai.koog.agents.core.tools.validate
import dev.alessandrojcm.banking.TransactionCategory.ENTERTAINMENT
import dev.alessandrojcm.banking.TransactionCategory.FOOD_AND_DINING
import dev.alessandrojcm.banking.TransactionCategory.GROCERIES
import dev.alessandrojcm.banking.TransactionCategory.HEALTH
import dev.alessandrojcm.banking.TransactionCategory.HOME_IMPROVEMENT
import dev.alessandrojcm.banking.TransactionCategory.SHOPPING
import dev.alessandrojcm.banking.TransactionCategory.TRANSPORTATION
import dev.alessandrojcm.banking.TransactionCategory.UTILITIES
import kotlinx.serialization.Serializable

// The banking assistant's domain, as in Koog's notebook: contacts and transactions, plus the classified request the
// routing graph carries from the classifier to the transfers or analysis subgraph.

/** The demo user's id; the user is always 123. */
internal const val USER_ID: Int = 123

/**
 * Fails the tool call with a `ToolException`, which a program receives as a thrown `Error`, unless [userId] is
 * [USER_ID].
 */
internal fun requireKnownUser(userId: Int) {
    validate(userId == USER_ID) { "Unknown user $userId." }
}

/** One contact in the demo address book. */
@Serializable
data class Contact(
    val id: Int,
    val name: String,
    val surname: String? = null,
    val phoneNumber: String,
)

/** The demo user's contacts. */
val contactList: List<Contact> =
    listOf(
        Contact(100, "Alice", "Smith", "+1 415 555 1234"),
        Contact(101, "Bob", "Johnson", "+49 151 23456789"),
        Contact(102, "Charlie", "Williams", "+36 20 123 4567"),
        Contact(103, "Daniel", "Anderson", "+46 70 123 45 67"),
        Contact(104, "Daniel", "Garcia", "+34 612 345 678"),
    )

/** The contacts by id, for resolving a recipient. */
val contactById: Map<Int, Contact> = contactList.associateBy { it.id }

/** A spending category, with the title the user and the LLM see. */
@Serializable
enum class TransactionCategory(
    val title: String,
) {
    FOOD_AND_DINING("Food & Dining"),
    SHOPPING("Shopping"),
    TRANSPORTATION("Transportation"),
    ENTERTAINMENT("Entertainment"),
    GROCERIES("Groceries"),
    HEALTH("Health"),
    UTILITIES("Utilities"),
    HOME_IMPROVEMENT("Home Improvement"),
    ;

    companion object {
        /** The category whose [title] matches, ignoring case, or `null`. */
        fun fromTitle(value: String): TransactionCategory? = entries.find { it.title.equals(value, ignoreCase = true) }

        /** All titles, comma-separated, for prompts. */
        fun availableTitles(): String = entries.joinToString { it.title }
    }
}

/**
 * One transaction. The notebook's `LocalDateTime` becomes an ISO `YYYY-MM-DD` date: it serializes as a plain string
 * for a code-mode program, and ISO dates compare correctly as strings.
 */
@Serializable
data class Transaction(
    val merchant: String,
    val amount: Double,
    val category: TransactionCategory,
    val date: String,
)

/** Today, for the analysis prompt. */
internal const val TODAY = "2025-05-22"

private fun txn(
    merchant: String,
    amount: Double,
    category: TransactionCategory,
    date: String,
) = Transaction(merchant, amount, category, date)

/** The demo user's spending for May 2025: the notebook's 43 transactions. */
val sampleTransactions: List<Transaction> =
    listOf(
        txn("Starbucks", 5.99, FOOD_AND_DINING, "2025-05-22"),
        txn("Amazon", 129.99, SHOPPING, "2025-05-22"),
        txn("Shell Gas Station", 45.50, TRANSPORTATION, "2025-05-21"),
        txn("Netflix", 15.99, ENTERTAINMENT, "2025-05-21"),
        txn("AMC Theaters", 32.50, ENTERTAINMENT, "2025-05-20"),
        txn("Whole Foods", 89.75, GROCERIES, "2025-05-20"),
        txn("Target", 67.32, SHOPPING, "2025-05-20"),
        txn("CVS Pharmacy", 23.45, HEALTH, "2025-05-19"),
        txn("Subway", 12.49, FOOD_AND_DINING, "2025-05-19"),
        txn("Spotify Premium", 9.99, ENTERTAINMENT, "2025-05-19"),
        txn("AT&T", 85.00, UTILITIES, "2025-05-18"),
        txn("Home Depot", 156.78, HOME_IMPROVEMENT, "2025-05-18"),
        txn("Amazon", 129.99, SHOPPING, "2025-05-17"),
        txn("Starbucks", 5.99, FOOD_AND_DINING, "2025-05-17"),
        txn("Whole Foods", 89.75, GROCERIES, "2025-05-16"),
        txn("CVS Pharmacy", 23.45, HEALTH, "2025-05-15"),
        txn("AT&T", 85.00, UTILITIES, "2025-05-14"),
        txn("Xbox Game Pass", 14.99, ENTERTAINMENT, "2025-05-14"),
        txn("Aldi", 76.45, GROCERIES, "2025-05-13"),
        txn("Chipotle", 15.75, FOOD_AND_DINING, "2025-05-13"),
        txn("Best Buy", 299.99, SHOPPING, "2025-05-12"),
        txn("Olive Garden", 89.50, FOOD_AND_DINING, "2025-05-12"),
        txn("Whole Foods", 112.34, GROCERIES, "2025-05-11"),
        txn("Old Navy", 45.99, SHOPPING, "2025-05-11"),
        txn("Panera Bread", 18.25, FOOD_AND_DINING, "2025-05-10"),
        txn("Costco", 245.67, GROCERIES, "2025-05-10"),
        txn("Five Guys", 22.50, FOOD_AND_DINING, "2025-05-09"),
        txn("Macy's", 156.78, SHOPPING, "2025-05-09"),
        txn("Hulu Plus", 12.99, ENTERTAINMENT, "2025-05-08"),
        txn("Whole Foods", 94.23, GROCERIES, "2025-05-08"),
        txn("Texas Roadhouse", 78.90, FOOD_AND_DINING, "2025-05-08"),
        txn("Walmart", 167.89, SHOPPING, "2025-05-07"),
        txn("Chick-fil-A", 14.75, FOOD_AND_DINING, "2025-05-07"),
        txn("Aldi", 82.45, GROCERIES, "2025-05-06"),
        txn("TJ Maxx", 67.90, SHOPPING, "2025-05-06"),
        txn("P.F. Chang's", 95.40, FOOD_AND_DINING, "2025-05-05"),
        txn("Whole Foods", 78.34, GROCERIES, "2025-05-04"),
        txn("H&M", 89.99, SHOPPING, "2025-05-03"),
        txn("Red Lobster", 112.45, FOOD_AND_DINING, "2025-05-02"),
        txn("Whole Foods", 67.23, GROCERIES, "2025-05-02"),
        txn("Marshalls", 123.45, SHOPPING, "2025-05-01"),
        txn("Buffalo Wild Wings", 45.67, FOOD_AND_DINING, "2025-05-01"),
        txn("Aldi", 145.78, GROCERIES, "2025-05-01"),
    )

/** The kind of request the classifier detected, routing the graph to the transfers or analysis subgraph. */
@Serializable
enum class RequestType {
    Transfer,
    Analytics,
}

/** The bank request the classifier produced: what kind it is, and the text the routed subgraph must act on. */
@Serializable
data class ClassifiedBankRequest(
    val requestType: RequestType,
    val userRequest: String,
)
