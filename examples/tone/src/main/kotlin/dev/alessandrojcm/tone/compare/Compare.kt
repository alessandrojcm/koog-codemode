package dev.alessandrojcm.tone.compare

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.OpenCodeGo
import dev.alessandrojcm.tone.DEMO_DOCUMENT
import dev.alessandrojcm.tone.RunStats
import dev.alessandrojcm.tone.ToneMode
import dev.alessandrojcm.tone.toneAgent
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/** The document both modes analyse: the demo review, kept small enough for a shared live-run budget. */
internal val COMPARISON_DOCUMENT: String = DEMO_DOCUMENT

/** A run is "correct" when the agent names one of the three tones; classification itself is fuzzy, see the report. */
private const val TONE_MARKER = "positive|negative|neutral"

private const val DEFAULT_RUNS = 1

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
    val correct: Boolean get() = Regex(TONE_MARKER, RegexOption.IGNORE_CASE).containsMatchIn(answer)
    val costUsd: Double
        get() =
            (stats.inputTokenCount * INPUT_USD_PER_MILLION + stats.outputTokenCount * OUTPUT_USD_PER_MILLION) /
                TOKENS_PER_MILLION
}

/**
 * Analyses [COMPARISON_DOCUMENT] `args[0]` times (default [DEFAULT_RUNS]) in each [ToneMode], or only in the modes
 * named by the remaining arguments, one run at a time.
 */
suspend fun main(args: Array<String>) {
    val apiKey =
        System.getenv(OpenCodeGo.API_KEY_ENV)
            ?: error("Set ${OpenCodeGo.API_KEY_ENV} (run through `mise run tone:compare`, which loads it with fnox).")
    val runs = args.firstOrNull()?.toInt() ?: DEFAULT_RUNS
    val modes = args.drop(1).map(ToneMode::valueOf).ifEmpty { ToneMode.entries }

    println(COMPARISON_DOCUMENT)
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
        println(
            "${mode.name} programs / leaf tool runs: ${modeResults.map {
                "${it.stats.programCount}/${it.stats.leafToolRunCount}"
            }}",
        )
    }
}

private const val ANSWER_PREVIEW = 160

/** A fresh executor per run, so each run is a new Go session with nothing cached from the last. */
private suspend fun solve(
    apiKey: String,
    mode: ToneMode,
): RunResult {
    val stats = RunStats()
    return OpenCodeGo.executor(apiKey).use { executor ->
        toneAgent(executor, OpenCodeGo.deepSeekV41Flash, OpenCodeGo.params, mode) {
            handleEvents { stats.record(this) }
        }.use { agent ->
            val start = TimeSource.Monotonic.markNow()
            val answer = agent.run(COMPARISON_DOCUMENT)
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
