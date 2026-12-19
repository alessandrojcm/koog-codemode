package dev.alessandrojcm.journal.memory

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

class ToolCallingTest {
    @Test
    fun `a crash with plain tool calling is retried from the start and charges the finished invoices again`() =
        runTest(timeout = 30.seconds) {
            val ledger = Ledger()
            val crash = CrashOnce(CRASH_AT_CHARGE)
            val executions = ConcurrentLinkedQueue<Pair<Int?, ChargeOutcome>>()
            val llmCalls = AtomicInteger()
            val agent =
                BillingAgent(
                    Llm(mockToolCallingLLM(), MOCK_MODEL, LLMParams(temperature = 0.0)),
                    ChargeTool(ledger, keyed = false) { outcome ->
                        executions += currentCoroutineContext()[Attempt]?.number to outcome
                        crash.afterCharge(outcome)
                    },
                    mode = BillingMode.TOOL_CALLING,
                    installFeatures = { handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } } },
                )

            val answer = LocalSupervisor(scope = backgroundScope).run(agent.supervised, "invoices", REQUEST)

            assertEquals(TOOL_CALLING_ANSWER, answer)
            // Attempt 1 asked the LLM once and died in edsger's charge; attempt 2 started the conversation over.
            assertEquals(3, llmCalls.get())
            val customers = INVOICES.map { it.first }
            assertEquals(
                customers.take(CRASH_AT_CHARGE),
                executions.filter { it.first == 1 }.map { it.second.charge.customer },
            )
            assertEquals(customers, executions.filter { it.first == 2 }.map { it.second.charge.customer })
            // No call key outside a program, so the ledger can't tell a repeat: every execution is a new charge.
            assertFalse(executions.any { it.second.duplicate })
            assertEquals(INVOICES.size + CRASH_AT_CHARGE, ledger.charges.size)

            val audit = LedgerAudit(ledger.charges)
            assertFalse(audit.chargedExactlyOnce)
            assertEquals(customers.take(CRASH_AT_CHARGE).associateWith { 2 }, audit.chargedMoreThanOnce)
            assertEquals(
                "ledger: 9 charges for 5 invoices; charged more than once: ada x2, grace x2, alan x2, edsger x2",
                audit.describe(),
            )
        }
}
