package dev.alessandrojcm.calculator.compare

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.utils.io.use
import dev.alessandrojcm.calculator.CalculatorMode
import dev.alessandrojcm.calculator.RunStats
import dev.alessandrojcm.calculator.calculatorAgent
import dev.alessandrojcm.examples.support.OpenCodeGo
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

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

// OpenCode Go's list prices for deepseek-v4.1-flash in USD per million tokens (GET /inference/go/v1/models,
// 2026-12-17), outside its peak-hour multiplier. Input is priced uncached: Koog's token counts don't say how much of
// it the provider served from its cache, so costs are an upper bound.
private const val INPUT_USD_PER_MILLION = 0.15
private const val OUTPUT_USD_PER_MILLION = 0.60
private const val TOKENS_PER_MILLION = 1_000_000.0

private class RunResult(
    val stats: RunStats,
    val wallTime: Duration,
    val answer: String,
) {
    val correct: Boolean get() = EXPECTED_ANSWER in answer.replace("−", "-")
    val costUsd: Double
        get() =
            (stats.inputTokenCount * INPUT_USD_PER_MILLION + stats.outputTokenCount * OUTPUT_USD_PER_MILLION) /
                TOKENS_PER_MILLION
}

/**
 * Solves [COMPARISON_PROBLEM] `args[0]` times (default [DEFAULT_RUNS]) in each [CalculatorMode], or only in the modes
 * named by the remaining arguments, one run at a time.
 */
suspend fun main(args: Array<String>) {
    val apiKey =
        System.getenv(OpenCodeGo.API_KEY_ENV)
            ?: error("Set ${OpenCodeGo.API_KEY_ENV} (run through `mise run compare`, which loads it with fnox).")
    val runs = args.firstOrNull()?.toInt() ?: DEFAULT_RUNS
    val modes = args.drop(1).map(CalculatorMode::valueOf).ifEmpty { CalculatorMode.entries }

    println(COMPARISON_PROBLEM)
    println()
    println(header())
    val results =
        modes.associateWith { mode ->
            (1..runs).map { run -> solve(apiKey, mode).also { println(row(mode.name, "$run", it)) } }
        }
    println()
    println("Averages")
    println(header())
    results.forEach { (mode, modeResults) -> println(averageRow(mode.name, modeResults)) }
    println()
    results.forEach { (mode, modeResults) ->
        println("${mode.name} answers:")
        modeResults.forEach { println("  - ${it.answer.lines().joinToString(" ").take(ANSWER_PREVIEW)}") }
        println("${mode.name} tool runs: ${modeResults.map { it.stats.toolRunsByName }}")
    }
}

private const val ANSWER_PREVIEW = 160

/** A fresh executor per run, so each run is a new Go session with nothing cached from the last. */
private suspend fun solve(
    apiKey: String,
    mode: CalculatorMode,
): RunResult {
    val stats = RunStats()
    return OpenCodeGo.executor(apiKey).use { executor ->
        calculatorAgent(executor, OpenCodeGo.deepSeekV41Flash, OpenCodeGo.params, mode) {
            handleEvents { stats.record(this) }
        }.use { agent ->
            val start = TimeSource.Monotonic.markNow()
            val answer = agent.run(COMPARISON_PROBLEM)
            RunResult(stats, start.elapsedNow(), answer)
        }
    }
}

private fun header(): String =
    columns("mode", "run", "correct", "wall s", "LLM calls", "LLM tool calls", "tool runs", "in tok", "out tok", "USD")

private fun row(
    mode: String,
    run: String,
    result: RunResult,
): String =
    columns(
        mode,
        run,
        "${result.correct}",
        "%.1f".format(Locale.ROOT, result.wallTime.toDouble(DurationUnit.SECONDS)),
        "${result.stats.llmCallCount}",
        "${result.stats.llmToolCallCount}",
        "${result.stats.toolRunsByName.values.sum()}",
        "${result.stats.inputTokenCount}",
        "${result.stats.outputTokenCount}",
        "%.5f".format(Locale.ROOT, result.costUsd),
    )

private fun averageRow(
    mode: String,
    results: List<RunResult>,
): String =
    columns(
        mode,
        "avg",
        "${results.count { it.correct }}/${results.size}",
        "%.1f".format(Locale.ROOT, results.map { it.wallTime.toDouble(DurationUnit.SECONDS) }.average()),
        "%.1f".format(Locale.ROOT, results.map { it.stats.llmCallCount }.average()),
        "%.1f".format(Locale.ROOT, results.map { it.stats.llmToolCallCount }.average()),
        "%.1f".format(
            Locale.ROOT,
            results
                .map {
                    it.stats.toolRunsByName.values
                        .sum()
                }.average(),
        ),
        "%.0f".format(Locale.ROOT, results.map { it.stats.inputTokenCount }.average()),
        "%.0f".format(Locale.ROOT, results.map { it.stats.outputTokenCount }.average()),
        "%.5f".format(Locale.ROOT, results.map { it.costUsd }.average()),
    )

private const val COLUMN_WIDTH = 14

private fun columns(vararg cells: String): String = cells.joinToString(" ") { it.padEnd(COLUMN_WIDTH) }
