package dev.alessandrojcm.journal.memory

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.examples.support.OpenCodeGo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/** Runs against OpenCode Go instead of the mock LLM. */
private const val LIVE_FLAG = "--live"

/** Bills with plain tool calling ([BillingMode.TOOL_CALLING]) instead of durable code mode. */
private const val TOOL_CALLING_FLAG = "--tool-calling"

private const val SESSION = "invoices-2026-12"

/** How long the crash waits for its snapshot to be stored; a live LLM's program may never take one. */
private val SNAPSHOT_WAIT = 5.seconds

/**
 * Bills [REQUEST], crashing the run in the [CRASH_AT_CHARGE]th charge, with `LocalSupervisor` retrying it: in durable
 * code mode by default, or with plain tool calling given `--tool-calling`. Against the mock LLM, or OpenCode Go given
 * `--live`.
 */
suspend fun main(args: Array<String>) {
    val live = LIVE_FLAG in args
    val mode = if (TOOL_CALLING_FLAG in args) BillingMode.TOOL_CALLING else BillingMode.CODE_MODE
    val llm =
        if (live) {
            val go = OpenCodeGo.live(OpenCodeGo.hy4Flash)
            Llm(OpenCodeGo.executor(OpenCodeGo.apiKey()), go.model, go.params)
        } else {
            val mock =
                when (mode) {
                    BillingMode.TOOL_CALLING -> mockToolCallingLLM()
                    BillingMode.CODE_MODE -> mockLLM()
                }
            Llm(mock, MOCK_MODEL, LLMParams(temperature = 0.0))
        }
    println("LLM: ${if (live) "OpenCode Go, ${llm.model.id}" else "mock"}; mode $mode; session $SESSION")
    println("> $REQUEST")

    val durability = InMemoryDurability()
    val crash =
        CrashOnce(CRASH_AT_CHARGE) {
            // Only a code-mode program takes snapshots; tool calling has none to wait for.
            if (mode == BillingMode.CODE_MODE) {
                val _ =
                    withTimeoutOrNull(SNAPSHOT_WAIT) {
                        durability.snapshots.stored.first { it >= SNAPSHOT_BEFORE_CRASH }
                    }
            }
        }
    val ledger = Ledger()
    val charge =
        ChargeTool(ledger, keyed = mode == BillingMode.CODE_MODE) { outcome ->
            val attempt = checkNotNull(currentCoroutineContext()[Attempt]).number
            val charge = outcome.charge
            val what = if (outcome.duplicate) "already charged, same receipt" else "charged"
            println(
                "  attempt $attempt: charge ${charge.customer} ${charge.cents} -> ${charge.receipt} " +
                    "($what; key ${charge.idempotencyKey})",
            )
            crash.afterCharge(outcome)
        }
    val llmCalls = AtomicInteger()
    val agent =
        BillingAgent(
            llm,
            charge,
            durability,
            mode,
            installFeatures = {
                handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } }
            },
            programRuns = { println("  ${describe(it)}") },
        )

    val answer = llm.executor.use { billOrDescribeFailure(agent, SESSION) }

    println("< $answer")
    println("LLM calls: $llmCalls")
    println("Ledger:")
    ledger.charges.forEach { println("  ${it.receipt}: ${it.customer} ${it.cents} (key ${it.idempotencyKey})") }
    println(LedgerAudit(ledger.charges).describe())
}

private fun describe(report: ProgramRunReport): String =
    buildString {
        append("program run ${report.runId}, epoch ${report.epoch ?: "none"}: ")
        report.resumedFromSnapshot?.let { append("resumed from the snapshot after $it results; ") }
        append("replayed ${report.replayedCalls} from the journal, ran ${report.liveCalls} live")
        if (report.returnedRecordedOutput) append("; returned the recorded output")
        report.failure?.let { append("; stopped: ${it.javaClass.simpleName}: ${it.message.orEmpty()}") }
    }
