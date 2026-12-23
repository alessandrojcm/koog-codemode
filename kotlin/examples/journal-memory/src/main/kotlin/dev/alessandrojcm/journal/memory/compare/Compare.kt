package dev.alessandrojcm.journal.memory.compare

import dev.alessandrojcm.examples.support.Comparison
import dev.alessandrojcm.journal.memory.BillingMode
import dev.alessandrojcm.journal.memory.CRASH_AT_CHARGE
import dev.alessandrojcm.journal.memory.REQUEST
import dev.alessandrojcm.journal.memory.measuredRun

/**
 * Bills [REQUEST] `args[0]` times (default once) in each [BillingMode], or only in the modes named by the remaining
 * arguments, one run at a time, each crashing in its [CRASH_AT_CHARGE]th charge and retried in the same process. A run
 * is correct when the ledger shows every invoice charged exactly once; LLM calls and tokens include the retry.
 */
suspend fun main(args: Array<String>) {
    val task =
        "$REQUEST\n\nEach run crashes after charge $CRASH_AT_CHARGE is applied, before the agent sees its receipt, " +
            "and LocalSupervisor retries it. Correct: every customer charged exactly once."
    Comparison(BillingMode.entries).run(args, task, ::println) { executor, llm, mode ->
        measuredRun(executor, llm, mode)
    }
}
