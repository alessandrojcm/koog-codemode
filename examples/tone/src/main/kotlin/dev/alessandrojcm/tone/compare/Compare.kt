package dev.alessandrojcm.tone.compare

import dev.alessandrojcm.examples.support.OpenCodeGo
import dev.alessandrojcm.tone.DEMO_DOCUMENT
import dev.alessandrojcm.tone.MeasuredRun
import dev.alessandrojcm.tone.ToneMode
import dev.alessandrojcm.tone.measuredRun
import dev.alessandrojcm.tone.reports
import dev.alessandrojcm.tone.summarize
import java.util.Locale
import kotlin.time.DurationUnit

private const val DEFAULT_RUNS = 1

// OpenCode Go's list prices for hy4-flash in USD per million tokens (GET /inference/go/v1/models, 2026-12-17). Input is
// priced uncached: Koog's token counts don't say how much of it the provider served from its cache, so costs are an
// upper bound.
private const val INPUT_USD_PER_MILLION = 0.07
private const val OUTPUT_USD_PER_MILLION = 0.281
private const val TOKENS_PER_MILLION = 1_000_000.0

private val EXPECTED = summarize(DEMO_DOCUMENT)

private val MeasuredRun.correct: Boolean get() = reports(answer, EXPECTED)

private val MeasuredRun.costUsd: Double
    get() =
        (stats.inputTokenCount * INPUT_USD_PER_MILLION + stats.outputTokenCount * OUTPUT_USD_PER_MILLION) /
            TOKENS_PER_MILLION

/**
 * Analyses [DEMO_DOCUMENT] `args[0]` times (default [DEFAULT_RUNS]) in each [ToneMode], or only in the modes named by
 * the remaining arguments, one run at a time.
 */
suspend fun main(args: Array<String>) {
    val apiKey = OpenCodeGo.apiKey()
    val runs = args.firstOrNull()?.toInt() ?: DEFAULT_RUNS
    val modes = args.drop(1).map(ToneMode::valueOf).ifEmpty { ToneMode.entries }

    println(DEMO_DOCUMENT)
    println()
    println("Expected: ${EXPECTED.counts}, overall ${EXPECTED.overall}")
    println()
    println(header())
    val results =
        modes.associateWith { mode ->
            (1..runs).map { run ->
                // A fresh executor per run, so each run is a new Go session with nothing cached from the last.
                OpenCodeGo
                    .executor(apiKey)
                    .use { executor -> measuredRun(executor, DEMO_DOCUMENT, mode) }
                    .also { println(row(mode.name, "$run", it)) }
            }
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

private const val ANSWER_PREVIEW = 300

private fun header(): String =
    columns("mode", "run", "correct", "wall s", "LLM calls", "LLM tool calls", "tool runs", "in tok", "out tok", "USD")

private fun row(
    mode: String,
    run: String,
    result: MeasuredRun,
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
    results: List<MeasuredRun>,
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
