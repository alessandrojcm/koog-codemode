package dev.alessandrojcm.codemode

/**
 * Where a tool call a code-mode program made comes from, as the tool reads it from its metadata with
 * [CodeModeTool.programCallOf].
 *
 * @property codeModeToolName the name of the code-mode tool that ran the program, such as `run_code`.
 * @property codeModeCallId the tool-call id of that code-mode call, or `null` if the LLM gave it none or neither
 *   [CodeModeTracing] nor [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode] is installed to tell
 *   it.
 * @property runId the program run's id: [DurableRuns.runId][dev.alessandrojcm.codemode.durable.DurableRuns.runId] of
 *   the session and [codeModeCallId] when that is known, a random one otherwise.
 * @property callKey the call's key, `<runId>:<generation>:<callIndex>`, which is also its tool-call id in Koog's events
 *   (see [CodeModeTool.callKeyOf]).
 * @property callIndex the call's place in program order: the `n`th tool call the program made, from 0.
 */
public data class ProgramCall(
    val codeModeToolName: String,
    val codeModeCallId: String?,
    val runId: String,
    val callKey: String,
    val callIndex: Long,
)
