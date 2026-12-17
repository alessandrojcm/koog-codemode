package dev.alessandrojcm.codemode.durable

/**
 * What one execution of a durable program run did, reported by [DurableCodeMode] when it ends. Replayed calls emit no
 * Koog tool events or spans, because they don't run; this report is how a recovered run shows up.
 *
 * @property runId the program run's run id, `<agent run id>:<run_code tool-call id>`.
 * @property epoch the epoch this execution acquired the run with, or `null` if it stopped before acquiring it (for
 *   example with [ProgramMismatchException], or a store error in `acquire`).
 * @property replayedCalls how many tool calls the journal answered without running them.
 * @property liveCalls how many tool calls ran live and were appended to the journal.
 * @property returnedRecordedOutput `true` if the run had already finished, so its recorded output was returned and the
 *   program did not run at all.
 * @property failure why the execution stopped the agent run, or `null` if it delivered an output to the LLM. A tool's
 *   own failure is a result the program sees, not a failure here.
 */
public data class ProgramRunReport(
    val runId: String,
    val epoch: Long?,
    val replayedCalls: Int,
    val liveCalls: Int,
    val returnedRecordedOutput: Boolean,
    val failure: Throwable?,
) {
    /** `true` if this execution resumed a run an earlier one had started: it replayed calls or a recorded output. */
    val recovered: Boolean get() = replayedCalls > 0 || returnedRecordedOutput
}

/**
 * Receives a [ProgramRunReport] for every durable program run a [DurableCodeMode] agent executes. Register it with
 * [DurableCodeMode.Config.onProgramRun]; [ProgramRunSpanAdapter] is one that puts the report on OpenTelemetry spans.
 *
 * Called once per execution, after the run's last journal write and before its `run_code` tool call completes (and so
 * before Koog's tool events and spans for that call end), on the coroutine that ran the program. It must not block
 * and must not throw: an exception escapes into the node and fails the agent run.
 */
public fun interface ProgramRunListener {
    /** Called when a durable program run's execution ends, with what it did. */
    public fun onProgramRun(report: ProgramRunReport)
}
