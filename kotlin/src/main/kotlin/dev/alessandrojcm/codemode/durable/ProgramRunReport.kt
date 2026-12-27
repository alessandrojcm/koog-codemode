package dev.alessandrojcm.codemode.durable

/**
 * What one execution of a durable program run did, reported by [DurableCodeMode] when it ends. Replayed calls emit no
 * Koog tool events or spans, because they don't run; this report is how a recovered run shows up.
 *
 * @property runId the program run's run id, [DurableRuns.runId] of the agent run id and the `run_code` tool-call id.
 * @property epoch the epoch this execution claimed the run with, or `null` if it stopped before claiming it (for
 *   example with [ProgramMismatchException], or a store error in `claim`). For a run that had finished but whose
 *   epoch was already above the one this execution asked for, the run's current epoch.
 * @property resumedFromSnapshot how many results the snapshot this execution resumed from had delivered, or `null` if
 *   it did not resume from one: it started the program from the beginning (replaying the journal, if any), returned a
 *   recorded output, or stopped before the program started. The native library reports where a run started when the
 *   run stops, so it is also `null` if the execution was cancelled before then. The calls those results answered were
 *   not made again, so [replayedCalls] does not count them.
 * @property replayedCalls how many tool calls the journal answered without running them, after the snapshot if it
 *   resumed from one.
 * @property liveCalls how many tool calls ran live and were appended to the journal. A call whose result never reached
 *   the journal is not among them, but among [unjournaledCalls].
 * @property returnedRecordedOutput `true` if the run had already finished, so its recorded output was returned and the
 *   program did not run at all.
 * @property failure why the execution stopped the agent run, or `null` if it delivered an output to the LLM. A tool's
 *   own failure is a result the program sees, not a failure here.
 * @property unjournaledCalls how many tool calls started to run live without their result reaching the journal: the
 *   execution stopped while they ran, their append failed, or the program ended without awaiting them. Their tools
 *   may have applied their effects, and a recovery that makes them again runs them with the same call keys (see
 *   [CodeModeTool.callKeyOf][dev.alessandrojcm.codemode.CodeModeTool.callKeyOf]).
 */
public data class ProgramRunReport(
    val runId: String,
    val epoch: Long?,
    val resumedFromSnapshot: Long?,
    val replayedCalls: Int,
    val liveCalls: Int,
    val returnedRecordedOutput: Boolean,
    val failure: Throwable?,
    val unjournaledCalls: Int = 0,
) {
    /**
     * `true` if this execution resumed a run an earlier one had started: it resumed from a snapshot, replayed calls or
     * returned a recorded output.
     */
    val recovered: Boolean get() = resumedFromSnapshot != null || replayedCalls > 0 || returnedRecordedOutput
}

/**
 * Receives a [ProgramRunReport] for every durable program run a [DurableCodeMode] agent executes. Register it with
 * [DurableCodeMode.Config.onProgramRun]. `ProgramRunSpanAdapter`, in the `koog-codemode-opentelemetry` module, is one
 * that puts the report on OpenTelemetry spans.
 *
 * Called once per execution, after the run's last journal write and before its `run_code` tool call completes (and so
 * before Koog's tool events and spans for that call end), on the coroutine that ran the program. It must not block
 * and must not throw: an exception escapes into the node and fails the agent run.
 */
public fun interface ProgramRunListener {
    /** Called when a durable program run's execution ends, with what it did. */
    public fun onProgramRun(report: ProgramRunReport)
}
