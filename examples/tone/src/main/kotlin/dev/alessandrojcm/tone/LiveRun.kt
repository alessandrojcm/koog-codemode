package dev.alessandrojcm.tone

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.OpenCodeGo
import kotlin.time.Duration
import kotlin.time.TimeSource

/**
 * What live runs call: hy4-flash, the cheapest model on OpenCode Go with tool calling on Chat Completions. It accepts
 * only reasoning effort `none` or `high`, so live runs keep the model's default.
 */
val LIVE_LLM: LlmSetup = LlmSetup(OpenCodeGo.hy4Flash, OpenCodeGo.defaultReasoningParams)

/** A preview of a tool result short enough for a live run's log, so the structured results stay readable. */
private const val RESULT_PREVIEW = 120

/**
 * Analyses [document] in [mode] on [executor], reporting each tool call, its result and how the run ended to [log].
 * In code mode the tool calls include each call the program makes, after its `run_code` call. `Main`'s run.
 */
suspend fun analyseLogging(
    executor: PromptExecutor,
    document: String,
    mode: ToneMode,
    log: (String) -> Unit,
): String =
    toneAgent(executor, mode) {
        handleEvents {
            onToolCallStarting { log("Tool called: ${it.toolName}, args=${it.toolArgs}") }
            onToolCallCompleted { log("Tool result: ${it.toolName} -> ${preview(it.toolResult?.toString())}") }
            onAgentExecutionFailed { log("Agent error: ${it.error}") }
            onAgentCompleted { log("Final result: ${it.result ?: "(none)"}") }
        }
    }.use { agent ->
        log("> $document")
        agent.run(document)
    }

private fun preview(result: String?): String = result?.take(RESULT_PREVIEW) ?: "(none)"

/** One measured run of the agent: what it took, from Koog's events, and its answer. */
class MeasuredRun(
    val stats: RunStats,
    val wallTime: Duration,
    val answer: String,
)

/** Analyses [document] in [mode] on [executor] and measures the run. `Compare`'s run. */
suspend fun measuredRun(
    executor: PromptExecutor,
    document: String,
    mode: ToneMode,
): MeasuredRun {
    val stats = RunStats()
    return toneAgent(executor, mode) {
        handleEvents { stats.record(this) }
    }.use { agent ->
        val start = TimeSource.Monotonic.markNow()
        val answer = agent.run(document)
        MeasuredRun(stats, start.elapsedNow(), answer)
    }
}

/** The tone an answer gives as overall: the first tone after "overall" in its sentence, or one right before it. */
private val OVERALL_TONE =
    Regex("""overall[^.\n]*?\b(positive|negative|neutral)\b|\b(positive|negative|neutral)\W{0,3}overall""")

/**
 * Whether [answer] reports [expected]: it gives the overall tone and states each tone's sentence count. Loose on
 * purpose, as a model words its answer freely; a wrong count or overall tone still fails it.
 */
fun reports(
    answer: String,
    expected: ToneSummary,
): Boolean {
    val text = answer.lowercase()
    val overall =
        OVERALL_TONE
            .find(text)
            ?.groupValues
            ?.drop(1)
            ?.firstOrNull(String::isNotEmpty)
    val counts = Tone.entries.map { expected.counts[it] ?: 0 }.distinct()
    return overall == expected.overall.name.lowercase() && counts.all { Regex("""\b$it\b""").containsMatchIn(text) }
}
