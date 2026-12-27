package dev.alessandrojcm.journal.memory

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val SESSION = "invoices"
private const val RUN_ID = "$SESSION:$RUN_CODE_CALL_ID"

/** One execution of `charge`: in which attempt, and what the ledger did. */
private data class Execution(
    val attempt: Int?,
    val outcome: ChargeOutcome,
)

/**
 * A process running the billing agent: its own in-memory stores and agent, and a [ledger] that may be shared with
 * another process, as a payment provider is.
 */
private class Process(
    val ledger: Ledger = Ledger(),
    crashAt: Int? = null,
) {
    val durability = InMemoryDurability()
    val executions = ConcurrentLinkedQueue<Execution>()
    val reports = ConcurrentLinkedQueue<ProgramRunReport>()
    val llmCalls = AtomicInteger()
    private val crash =
        crashAt?.let { CrashOnce(it) { durability.snapshots.stored.first { n -> n >= SNAPSHOT_BEFORE_CRASH } } }
    val agent =
        BillingAgent(
            Llm(mockLLM(), MOCK_MODEL, LLMParams(temperature = 0.0)),
            ChargeTool(ledger) { outcome ->
                executions += Execution(currentCoroutineContext()[Attempt]?.number, outcome)
                crash?.afterCharge(outcome)
            },
            durability,
            installFeatures = { handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } } },
            programRuns = { reports += it },
        )

    fun customers(attempt: Int): List<String> =
        executions.filter { it.attempt == attempt }.map { it.outcome.charge.customer }
}

class BillingAgentTest {
    @Test
    fun `a crash mid-program is retried in the same process and charges nobody twice`() =
        runTest(timeout = 30.seconds) {
            val process = Process(crashAt = CRASH_AT_CHARGE)

            val answer = LocalSupervisor(scope = backgroundScope).run(process.agent.supervised, SESSION, REQUEST)

            assertEquals(ANSWER, answer)
            // Attempt 2 took the program from the checkpoint, so the LLM was only asked to read the receipts.
            assertEquals(2, process.llmCalls.get())
            // Attempt 1 charged four customers, dying in the fourth. Attempt 2 resumed from a snapshot, so it made no
            // call for ada or grace, and the snapshot or the journal answered alan's.
            assertEquals(listOf("ada", "grace", "alan", "edsger"), process.customers(1))
            assertEquals(listOf("edsger", "barbara"), process.customers(2))
            val edsger = process.executions.filter { it.outcome.charge.customer == "edsger" }
            assertEquals(listOf(false, true), edsger.map { it.outcome.duplicate }, "the retry found edsger's charge")
            assertEquals(
                INVOICES,
                process.ledger.charges.map { it.customer to it.cents },
                "every invoice charged exactly once",
            )
            assertEquals((1..5).map { "rcpt-$it" }, process.ledger.charges.map { it.receipt })
            assertTrue(LedgerAudit(process.ledger.charges).chargedExactlyOnce)

            val (crashed, recovered) = process.reports.toList()
            assertIs<SimulatedCrash>(crashed.failure)
            // A live call counts once its result is journaled, so edsger's, in flight at the crash, doesn't.
            // The charge of edsger was in flight: applied, but cut off before the journal had it.
            assertEquals(ProgramRunReport(RUN_ID, 1, null, 0, 3, false, crashed.failure, unjournaledCalls = 1), crashed)
            // The snapshot asked for after two results stops the run at its next step, by which time alan's result
            // may have arrived too: it covers two results or three. The journal replays whatever it doesn't cover.
            val snapshot = checkNotNull(recovered.resumedFromSnapshot)
            assertTrue(snapshot in SNAPSHOT_BEFORE_CRASH..3, "resumed from the snapshot after $snapshot results")
            assertEquals(ProgramRunReport(RUN_ID, 2, snapshot, (3 - snapshot).toInt(), 2, false, null), recovered)
            val journal = checkNotNull(process.durability.journal.read(RUN_ID))
            assertEquals(2, journal.epoch)
            assertEquals(5, journal.calls.size)
        }

    @Test
    fun `a new process has none of the old one's in-memory journals, so it runs the program from the start`() =
        runTest(timeout = 30.seconds) {
            // The payment provider outlives both processes; the journals, snapshots and checkpoints don't.
            val ledger = Ledger()
            val first = Process(ledger, crashAt = CRASH_AT_CHARGE)
            val _ =
                assertFailsWith<SupervisedSessionFailedException> {
                    LocalSupervisor(maxAttempts = 1, scope = backgroundScope)
                        .run(first.agent.supervised, SESSION, REQUEST)
                }

            val second = Process(ledger)
            val answer = LocalSupervisor(scope = backgroundScope).run(second.agent.supervised, SESSION, REQUEST)

            assertEquals(ANSWER, answer)
            // Nothing to restore: the new process asked the LLM for the program again and ran every call live.
            assertEquals(2, second.llmCalls.get())
            assertEquals(INVOICES.map { it.first }, second.customers(1))
            assertEquals(ProgramRunReport(RUN_ID, 1, null, 0, 5, false, null), second.reports.single())
            // The new journal has a generation of its own, so its call keys are new although the mock LLM gave the
            // run_code call the same id: the ledger can't tell the repeats, and the four customers charged before the
            // crash are charged again. That is what losing the journal costs.
            assertEquals(List(5) { false }, second.executions.map { it.outcome.duplicate })
            val charged = second.executions.size + CRASH_AT_CHARGE
            assertEquals(charged, ledger.charges.size)
            assertTrue(ledger.charges.all { it.idempotencyKey.startsWith("$RUN_ID:") })
        }
}
