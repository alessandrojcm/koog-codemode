package dev.alessandrojcm.codemode.opentelemetry

import ai.koog.agents.features.opentelemetry.attribute.CustomAttribute
import ai.koog.agents.features.opentelemetry.attribute.GenAIAttributes
import ai.koog.agents.features.opentelemetry.integration.SpanAdapter
import ai.koog.agents.features.opentelemetry.span.GenAIAgentSpan
import ai.koog.agents.features.opentelemetry.span.SpanType
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.DurableRuns
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import java.util.concurrent.ConcurrentHashMap

/**
 * Puts each durable program run's [ProgramRunReport] on the `execute_tool run_code` span of Koog's OpenTelemetry
 * feature, so a trace shows whether a program run was recovered and how much of it was replayed: replayed calls have
 * no spans of their own. Register it with both features:
 *
 * ```kotlin
 * val programRuns = ProgramRunSpanAdapter()
 * install(OpenTelemetry) { addSpanAdapter(programRuns) }
 * install(DurableCodeMode) { onProgramRun(programRuns) }
 * ```
 *
 * The span gets these attributes:
 * - [RUN_ID]: the program run's run id;
 * - [EPOCH]: the epoch the execution claimed the run with, if it got that far;
 * - [RESUMED_FROM_SNAPSHOT]: how many results the snapshot it resumed from had delivered, if it resumed from one;
 * - [REPLAYED_CALLS] and [LIVE_CALLS]: how many calls the journal answered, and how many ran live;
 * - [RECORDED_OUTPUT]: whether the run had already finished, so its recorded output was returned.
 *
 * OpenTelemetry takes a single span adapter; give this one any other adapter (Langfuse's, Weave's) as [delegate], and
 * it passes every span on to it. Reports wait for their span in memory, so register this adapter with
 * [DurableCodeMode] only in agents that also install OpenTelemetry with it.
 */
public class ProgramRunSpanAdapter(
    private val delegate: SpanAdapter? = null,
) : SpanAdapter(),
    ProgramRunListener {
    private val reports = ConcurrentHashMap<String, ProgramRunReport>()

    override fun onProgramRun(report: ProgramRunReport) {
        reports[report.runId] = report
    }

    override fun onBeforeSpanStarted(span: GenAIAgentSpan) {
        delegate?.onBeforeSpanStarted(span)
    }

    override fun onBeforeSpanFinished(span: GenAIAgentSpan) {
        if (span.type == SpanType.EXECUTE_TOOL) {
            // A durable run's run id comes from the agent run id and the run_code tool-call id: the span's conversation
            // and call ids.
            val conversation = span.attributes.firstNotNullOfOrNull { (it as? GenAIAttributes.Conversation.Id)?.id }
            val callId = span.attributes.firstNotNullOfOrNull { (it as? GenAIAttributes.Tool.Call.Id)?.id }
            if (conversation != null && callId != null) {
                reports.remove(DurableRuns.runId(conversation, callId))?.let { span.addAttributes(it.attributes()) }
            }
        }
        delegate?.onBeforeSpanFinished(span)
    }

    private fun ProgramRunReport.attributes() =
        listOfNotNull(
            CustomAttribute(RUN_ID, runId),
            epoch?.let { CustomAttribute(EPOCH, it) },
            resumedFromSnapshot?.let { CustomAttribute(RESUMED_FROM_SNAPSHOT, it) },
            CustomAttribute(REPLAYED_CALLS, replayedCalls),
            CustomAttribute(LIVE_CALLS, liveCalls),
            CustomAttribute(RECORDED_OUTPUT, returnedRecordedOutput),
        )

    /** The span attributes' keys. */
    public companion object {
        /** The program run's run id. */
        public const val RUN_ID: String = "koog.codemode.run.id"

        /** The epoch the execution claimed the run with; absent if it stopped before claiming it. */
        public const val EPOCH: String = "koog.codemode.run.epoch"

        /** How many results the snapshot the execution resumed from had delivered; absent if it resumed from none. */
        public const val RESUMED_FROM_SNAPSHOT: String = "koog.codemode.run.resumed_from_snapshot"

        /** How many tool calls the journal answered without running them. */
        public const val REPLAYED_CALLS: String = "koog.codemode.run.replayed_calls"

        /** How many tool calls ran live and were journaled. */
        public const val LIVE_CALLS: String = "koog.codemode.run.live_calls"

        /** Whether the run had finished before, so its recorded output was returned without running the program. */
        public const val RECORDED_OUTPUT: String = "koog.codemode.run.recorded_output"
    }
}
