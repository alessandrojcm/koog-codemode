package dev.alessandrojcm.banking.compare

import dev.alessandrojcm.banking.BankingMode
import dev.alessandrojcm.banking.demoPrompts
import dev.alessandrojcm.banking.expectedRestaurantSpending
import dev.alessandrojcm.banking.measuredDemo
import dev.alessandrojcm.examples.support.Comparison
import java.util.Locale

/**
 * Runs [demoPrompts] through one agent `args[0]` times (default once) in each [BankingMode], or only in the modes named
 * by the remaining arguments, one run at a time.
 */
suspend fun main(args: Array<String>) {
    val expected =
        "Expected: one transfer of 25 to Alice (contact 100), and restaurant spending of " +
            "%.2f".format(Locale.ROOT, expectedRestaurantSpending)
    val task = demoPrompts.joinToString("\n") + "\n\n" + expected
    Comparison(BankingMode.entries).run(args, task, ::println) { executor, llm, mode ->
        measuredDemo(executor, llm, mode)
    }
}
