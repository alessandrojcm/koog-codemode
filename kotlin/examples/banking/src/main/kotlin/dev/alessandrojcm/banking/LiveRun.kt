package dev.alessandrojcm.banking

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.GoModel
import dev.alessandrojcm.examples.support.MeasuredRun
import dev.alessandrojcm.examples.support.Outcome
import dev.alessandrojcm.examples.support.measureRun
import java.util.Locale
import kotlin.math.abs

/** The contact the demo transfer goes to: Alice Smith. */
private const val DEMO_RECIPIENT_ID = 100

/** The amount the demo transfer sends. */
private const val DEMO_AMOUNT = 25.0

/** How close an amount must be to count as the expected one, for floating-point sums. */
private const val HALF_CENT = 0.005

/** This month, as the `YYYY-MM` prefix of [TODAY]. */
private val THIS_MONTH = TODAY.substringBeforeLast('-')

/** The demo's restaurant spending this month: its Food & Dining transactions, summed from the domain data. */
internal val expectedRestaurantSpending: Double =
    sampleTransactions
        .filter { it.category == TransactionCategory.FOOD_AND_DINING && it.date.startsWith(THIS_MONTH) }
        .sumOf { it.amount }

/**
 * Whether a run of [demoPrompts] did what they ask: [applied] holds exactly one transfer, of 25 to Alice (contact 100),
 * and [spendingAnswer] states [expectedRestaurantSpending] to the cent, as a number of its own (thousands separators
 * allowed).
 */
internal fun demoCorrect(
    applied: List<Transfer>,
    spendingAnswer: String,
): Boolean {
    val transfer = applied.singleOrNull()
    val transferred =
        transfer != null && transfer.recipientId == DEMO_RECIPIENT_ID && abs(transfer.amount - DEMO_AMOUNT) < HALF_CENT
    val total = Regex.escape("%.2f".format(Locale.ROOT, expectedRestaurantSpending))
    val statesTotal = Regex("""(?<![\d.])$total(?!\d)""").containsMatchIn(spendingAnswer.replace(",", ""))
    return transferred && statesTotal
}

/**
 * Runs [demoPrompts] through one banking agent in [mode] on [executor] with [llm], as [runDemo] does, and measures the
 * run; it is correct when [demoCorrect] holds for the transfers applied and the last answer. `Compare`'s run.
 */
internal suspend fun measuredDemo(
    executor: PromptExecutor,
    llm: GoModel,
    mode: BankingMode,
): MeasuredRun =
    measureRun { stats ->
        val payments = Payments()
        bankingAgent(executor, llm, payments, mode) {
            handleEvents { stats.record(this) }
        }.use { agent ->
            val answers = demoPrompts.map { agent.run(it) }
            Outcome(answers.joinToString(" | "), demoCorrect(payments.applied, answers.last()))
        }
    }
