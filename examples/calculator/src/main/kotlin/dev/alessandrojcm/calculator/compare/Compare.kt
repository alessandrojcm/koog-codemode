package dev.alessandrojcm.calculator.compare

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.utils.io.use
import dev.alessandrojcm.calculator.CalculatorMode
import dev.alessandrojcm.calculator.calculatorAgent
import dev.alessandrojcm.examples.support.Comparison
import dev.alessandrojcm.examples.support.OpenCodeGo
import dev.alessandrojcm.examples.support.Outcome
import dev.alessandrojcm.examples.support.measureRun

/**
 * A calculation with long chains of dependent steps: (a) ≈ √18 ≈ 4.2426407, (b) = 1.4331276, (c) ≈ 2015.2735881, so
 * the answer is ≈ -14.072491.
 */
internal val COMPARISON_PROBLEM =
    """
    A lighthouse keeper's riddle. Work out three numbers, then combine them.
    (a) Estimate the square root of 18 with Newton's method: start at x = 7 and apply x ← (x + 18 / x) / 2 five times.
    (b) Evaluate the continued fraction 1 + 1/(2 + 1/(3 + 1/(4 + 1/(5 + 1/6)))).
    (c) A jar holds 1000 coins. At the end of each of 6 years the coins grow by 3.5% (multiply by 1.035) and then the
        keeper adds 120 coins.
    Answer (a) × (b) − (c) ÷ 100, to 6 decimal places.
    """.trimIndent()

/** The answer to [COMPARISON_PROBLEM] to 5 decimal places, which a correct answer contains. */
private const val EXPECTED_ANSWER = "-14.07249"

private const val DEFAULT_RUNS = 3

/**
 * Solves [COMPARISON_PROBLEM] `args[0]` times (default [DEFAULT_RUNS]) in each [CalculatorMode], or only in the modes
 * named by the remaining arguments, one run at a time.
 */
suspend fun main(args: Array<String>) {
    Comparison(CalculatorMode.entries, DEFAULT_RUNS, OpenCodeGo.deepSeekV41Flash)
        .run(args, COMPARISON_PROBLEM, ::println) {
            executor,
            llm,
            mode,
            ->
            measureRun { stats ->
                calculatorAgent(executor, llm.model, llm.params, mode) {
                    handleEvents { stats.record(this) }
                }.use { agent ->
                    val answer = agent.run(COMPARISON_PROBLEM)
                    Outcome(answer, EXPECTED_ANSWER in answer.replace("−", "-"))
                }
            }
        }
}
