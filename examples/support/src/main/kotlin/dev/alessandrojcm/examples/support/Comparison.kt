package dev.alessandrojcm.examples.support

import ai.koog.prompt.executor.model.PromptExecutor
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.DurationUnit
import kotlin.time.TimeSource

/** How a run ended: the agent's [answer], and whether the run did what the task asked. */
class Outcome(
    val answer: String,
    val correct: Boolean,
)

/** One measured agent run: what it took, from Koog's events, how long, and how it ended. */
class MeasuredRun(
    val stats: RunStats,
    val wallTime: Duration,
    val outcome: Outcome,
)

/**
 * Times [run], which records into the [RunStats] it is given: install `handleEvents { stats.record(this) }` on the
 * agent it runs.
 */
suspend fun measureRun(run: suspend (RunStats) -> Outcome): MeasuredRun {
    val stats = RunStats()
    val start = TimeSource.Monotonic.markNow()
    val outcome = run(stats)
    return MeasuredRun(stats, start.elapsedNow(), outcome)
}

/**
 * A before-and-after comparison of one task in each of an example's [modes]: typically plain tool calling, then code
 * mode. A comparison's `main` hands it its arguments, `[runs] [mode...]`, to run the task `runs` times (default
 * [defaultRuns]) in each mode, or only in the modes named.
 */
class Comparison<M : Enum<M>>(
    private val modes: List<M>,
    private val defaultRuns: Int = 1,
    private val defaultModel: GoModel = OpenCodeGo.hy4Flash,
) {
    /**
     * Prints [task] to [out], then runs it as `args` asks, one run at a time on a fresh Go session each (so nothing is
     * cached from the last), with [run] measuring each. Prints a row per run, each mode's averages, then the answers
     * and the tools each run used. Only the examples' entry points write to stdout, so they pass `::println`.
     */
    suspend fun run(
        args: Array<String>,
        task: String,
        out: (String) -> Unit,
        run: suspend (executor: PromptExecutor, llm: GoModel, mode: M) -> MeasuredRun,
    ) {
        val apiKey = OpenCodeGo.apiKey()
        val runs = args.firstOrNull()?.toInt() ?: defaultRuns
        val chosen = args.drop(1).map { name -> modes.single { it.name == name } }.ifEmpty { modes }
        val llm = OpenCodeGo.live(defaultModel)

        out(task)
        out("")
        out("Model: ${llm.model.id}")
        out("")
        out(header())
        val results =
            chosen.associateWith { mode ->
                (1..runs).map { index ->
                    OpenCodeGo
                        .executor(apiKey)
                        .use { executor -> run(executor, llm, mode) }
                        .also { out(row(mode.name, "$index", it, llm.price)) }
                }
            }
        out("")
        out("Averages")
        out(header())
        results.forEach { (mode, modeResults) -> out(averageRow(mode.name, modeResults, llm.price)) }
        out("")
        results.forEach { (mode, modeResults) ->
            out("${mode.name} answers:")
            modeResults.forEach { out("  - ${it.outcome.answer.lines().joinToString(" ").take(ANSWER_PREVIEW)}") }
            out("${mode.name} tool runs: ${modeResults.map { it.stats.toolRunsByName }}")
        }
    }

    private fun header(): String =
        columns(
            "mode",
            "run",
            "correct",
            "wall s",
            "LLM calls",
            "LLM tool calls",
            "tool runs",
            "in tok",
            "out tok",
            "USD",
        )

    private fun row(
        mode: String,
        run: String,
        result: MeasuredRun,
        price: Price,
    ): String =
        columns(
            mode,
            run,
            "${result.outcome.correct}",
            "%.1f".format(Locale.ROOT, result.wallTime.toDouble(DurationUnit.SECONDS)),
            "${result.stats.llmCallCount}",
            "${result.stats.llmToolCallCount}",
            "${result.stats.toolRunCount}",
            "${result.stats.inputTokenCount}",
            "${result.stats.outputTokenCount}",
            "%.5f".format(Locale.ROOT, price.usd(result.stats.inputTokenCount, result.stats.outputTokenCount)),
        )

    private fun averageRow(
        mode: String,
        results: List<MeasuredRun>,
        price: Price,
    ): String =
        columns(
            mode,
            "avg",
            "${results.count { it.outcome.correct }}/${results.size}",
            "%.1f".format(Locale.ROOT, results.map { it.wallTime.toDouble(DurationUnit.SECONDS) }.average()),
            "%.1f".format(Locale.ROOT, results.map { it.stats.llmCallCount }.average()),
            "%.1f".format(Locale.ROOT, results.map { it.stats.llmToolCallCount }.average()),
            "%.1f".format(Locale.ROOT, results.map { it.stats.toolRunCount }.average()),
            "%.0f".format(Locale.ROOT, results.map { it.stats.inputTokenCount }.average()),
            "%.0f".format(Locale.ROOT, results.map { it.stats.outputTokenCount }.average()),
            "%.5f".format(
                Locale.ROOT,
                results.map { price.usd(it.stats.inputTokenCount, it.stats.outputTokenCount) }.average(),
            ),
        )

    private fun columns(vararg cells: String): String = cells.joinToString(" ") { it.padEnd(COLUMN_WIDTH) }

    private companion object {
        const val ANSWER_PREVIEW = 300
        const val COLUMN_WIDTH = 14
    }
}
