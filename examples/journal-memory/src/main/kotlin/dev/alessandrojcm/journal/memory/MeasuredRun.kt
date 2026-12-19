package dev.alessandrojcm.journal.memory

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import dev.alessandrojcm.examples.support.GoModel
import dev.alessandrojcm.examples.support.MeasuredRun
import dev.alessandrojcm.examples.support.Outcome
import dev.alessandrojcm.examples.support.measureRun

/** The session the comparison's runs bill under. Each run has a supervisor and stores of its own. */
private const val COMPARE_SESSION = "invoices-compare"

/**
 * Bills [REQUEST] in [mode] on [executor] with [llm], crashing the run in the [CRASH_AT_CHARGE]th charge as `Main`
 * does, and measures it, the retry included. Unlike `Main`, the crash doesn't wait for a snapshot, so the time measured
 * is the run's own; code mode's recovery replays from the journal whatever the latest snapshot doesn't cover.
 *
 * The run is correct when the ledger shows every invoice charged exactly once ([LedgerAudit]); the outcome's answer
 * ends with the audit, so a `false` says who was charged twice. `Compare`'s run.
 */
suspend fun measuredRun(
    executor: PromptExecutor,
    llm: GoModel,
    mode: BillingMode,
): MeasuredRun =
    measureRun { stats ->
        val ledger = Ledger()
        val crash = CrashOnce(CRASH_AT_CHARGE)
        val agent =
            BillingAgent(
                Llm(executor, llm.model, llm.params),
                ChargeTool(ledger, keyed = mode == BillingMode.CODE_MODE, afterCharge = crash::afterCharge),
                mode = mode,
                installFeatures = { handleEvents { stats.record(this) } },
            )
        val answer = billOrDescribeFailure(agent, COMPARE_SESSION)
        val audit = LedgerAudit(ledger.charges)
        Outcome("$answer [${audit.describe()}]", audit.chargedExactlyOnce)
    }

/**
 * Runs [agent] on [REQUEST] under a [LocalSupervisor] as [session], answering with the agent's answer, or with why the
 * supervisor gave up: the ledger, not the answer, says whether the run was correct.
 */
suspend fun billOrDescribeFailure(
    agent: BillingAgent,
    session: String,
    supervisor: LocalSupervisor = LocalSupervisor(),
): String =
    try {
        supervisor.run(agent.supervised, session, REQUEST)
    } catch (e: SupervisedSessionFailedException) {
        "(gave up: ${e.cause ?: e})"
    }
