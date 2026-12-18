package dev.alessandrojcm.journal.memory

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.examples.support.OpenCodeGo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/** Runs against OpenCode Go instead of the mock LLM. */
private const val LIVE_FLAG = "--live"

private const val SESSION = "invoices-2026-12"

/** How long the crash waits for its snapshot to be stored; a live LLM's program may never take one. */
private val SNAPSHOT_WAIT = 5.seconds

suspend fun main(args: Array<String>) {
    val live = LIVE_FLAG in args
    val llm =
        if (live) {
            Llm(OpenCodeGo.executor(OpenCodeGo.apiKey()), OpenCodeGo.hy4Flash, OpenCodeGo.defaultReasoningParams)
        } else {
            Llm(mockLLM(), MOCK_MODEL, LLMParams(temperature = 0.0))
        }
    println("LLM: ${if (live) "OpenCode Go, ${llm.model.id}" else "mock"}; session $SESSION")
    println("> $REQUEST")

    val durability = InMemoryDurability()
    val crash =
        CrashOnce(CRASH_AT_CHARGE) {
            val _ =
                withTimeoutOrNull(SNAPSHOT_WAIT) { durability.snapshots.stored.first { it >= SNAPSHOT_BEFORE_CRASH } }
        }
    val ledger = Ledger()
    val charge =
        ChargeTool(ledger) { outcome ->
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
            installFeatures = {
                handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } }
            },
            programRuns = { println("  ${describe(it)}") },
        )

    val answer = llm.executor.use { LocalSupervisor().run(agent.supervised, SESSION, REQUEST) }

    println("< $answer")
    println("LLM calls: $llmCalls")
    println("Ledger:")
    ledger.charges.forEach { println("  ${it.receipt}: ${it.customer} ${it.cents} (key ${it.idempotencyKey})") }
    // Threads the native library attached to the JVM are not daemons, so the JVM would outlive main without this.
    exitProcess(0)
}

private fun describe(report: ProgramRunReport): String =
    buildString {
        append("program run ${report.runId}, epoch ${report.epoch ?: "none"}: ")
        report.resumedFromSnapshot?.let { append("resumed from the snapshot after $it results; ") }
        append("replayed ${report.replayedCalls} from the journal, ran ${report.liveCalls} live")
        if (report.returnedRecordedOutput) append("; returned the recorded output")
        report.failure?.let { append("; stopped: ${it.javaClass.simpleName}: ${it.message.orEmpty()}") }
    }
