package dev.alessandrojcm.journal.memory

import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import dev.alessandrojcm.codemode.CodeModeTool
import java.util.concurrent.atomic.AtomicInteger

/** The invoices to bill: customer and amount in cents. */
val INVOICES: List<Pair<String, Int>> =
    listOf("ada" to 1200, "grace" to 800, "alan" to 1500, "edsger" to 300, "barbara" to 950)

/** What the agent is asked. */
val REQUEST: String =
    "Charge these invoices (amounts in cents): " + INVOICES.joinToString { (customer, cents) -> "$customer $cents" }

/** The `charge` execution the example crashes in: the fourth, for edsger, once the snapshot after two results is in. */
const val CRASH_AT_CHARGE: Int = 4

/**
 * How many results, at least, the snapshot the example waits for before crashing covers. The run is asked for a
 * snapshot once two results are in, and stops for it at its next step, so the snapshot may cover the third as well.
 */
const val SNAPSHOT_BEFORE_CRASH: Long = 2

/** The program the mock LLM writes: one charge per invoice, one after another. */
val PROGRAM: String =
    """
    const invoices = [${INVOICES.joinToString { (customer, cents) -> "[\"$customer\", $cents]" }}]
    const receipts = []
    for (const [customer, cents] of invoices) {
      receipts.push(await tools.charge({ customer, cents }))
    }
    return receipts
    """.trimIndent()

/** The id the mock LLM gives its `run_code` call. A real LLM gives its own. */
const val RUN_CODE_CALL_ID: String = "call-1"

/** What the mock LLM answers once the program has returned the receipts. */
const val ANSWER: String = "Charged 5 invoices: rcpt-1, rcpt-2, rcpt-3, rcpt-4, rcpt-5."

/** The model the mock LLM pretends to be. */
val MOCK_MODEL: LLModel =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** A scripted LLM: it answers [REQUEST] with a `run_code` call of [PROGRAM], and the receipts with [ANSWER]. */
fun mockLLM(): PromptExecutor =
    getMockExecutor {
        val codeMode = CodeModeTool(listOf(ChargeTool(Ledger()).descriptor))
        mockLLMToolCall(codeMode, CodeModeTool.Args(PROGRAM), RUN_CODE_CALL_ID) onRequestEquals REQUEST
        mockLLMAnswer(ANSWER) onRequestContains "rcpt-5"
        mockLLMAnswer("unexpected request").asDefaultResponse
    }

/** Kills the agent run, as a crash would. An `Error`, because Koog turns a tool's `Exception` into a result. */
class SimulatedCrash(
    message: String,
) : Error(message)

/**
 * Crashes the agent run once, in the [at]th `charge` execution of this process, after [beforeCrash] returns. Use its
 * [afterCharge] as [ChargeTool]'s.
 */
class CrashOnce(
    private val at: Int,
    private val beforeCrash: suspend () -> Unit = {},
) {
    private val executions = AtomicInteger()

    /** Counts an execution, and crashes if it is the [at]th. */
    suspend fun afterCharge(outcome: ChargeOutcome) {
        if (executions.incrementAndGet() == at) {
            beforeCrash()
            throw SimulatedCrash(
                "crashed after charging ${outcome.charge.customer}, before the program got the receipt",
            )
        }
    }
}
