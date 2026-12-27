package dev.alessandrojcm.tone

import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.CodeModeTracing
import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** What the test reads of a span that ended. */
private data class EndedSpan(
    val name: String,
    val traceId: String,
    val spanId: String,
    val parentSpanId: String,
)

/** Koog names a tool call's span `execute_tool <tool name>`. */
private const val TOOL_SPAN_PREFIX = "execute_tool "

/**
 * Keeps every span as it ends, on the thread that ends it, so that every span of a run is here once the run returns.
 *
 * Not Koog's `addSpanExporter`: it puts the exporter behind the OpenTelemetry Kotlin SDK's batch span processor, whose
 * queue (0.3.0) is a plain list that spans ending on several threads at once append to without a lock, so under load
 * some of a fan-out's 150 concurrent spans were lost and the test waited for them in vain.
 */
@OptIn(ExperimentalApi::class)
private class CollectingSpanProcessor : SpanProcessor {
    val spans = MutableStateFlow(emptyList<EndedSpan>())

    override fun onEnd(span: ReadableSpan) {
        val ended = EndedSpan(span.name, span.spanContext.traceId, span.spanContext.spanId, span.parent.spanId)
        spans.update { it + ended }
    }

    override fun onStart(
        span: ReadWriteSpan,
        parentContext: Context,
    ) = Unit

    override fun onEnding(span: ReadWriteSpan) = Unit

    override fun isStartRequired(): Boolean = false

    override fun isEndRequired(): Boolean = true

    override suspend fun forceFlush(): OperationResultCode = OperationResultCode.Success

    override suspend fun shutdown(): OperationResultCode = OperationResultCode.Success
}

class ToneSpansTest {
    @OptIn(ExperimentalApi::class)
    @Test
    fun `with CodeModeTracing, each fan-out call gets its own span, a child of run_code's`() =
        runTest {
            val sentences = sentencesOf(DEMO_DOCUMENT)
            val collector = CollectingSpanProcessor()

            val _ =
                toneAgent(
                    fanOutExecutor(DEMO_DOCUMENT, "Negative overall."),
                    mode = ToneMode.CODE_MODE,
                ) {
                    install(OpenTelemetry) {
                        addSpanProcessor { collector }
                        setShutdownOnAgentClose(true)
                    }
                    install(CodeModeTracing)
                }.use { it.run(DEMO_DOCUMENT) }

            val leafCount = sentences.size * Tone.entries.size
            val toolSpans = collector.spans.value.filter { it.name.startsWith(TOOL_SPAN_PREFIX) }
            val (runCode, leaves) = toolSpans.partition { it.name == TOOL_SPAN_PREFIX + CodeModeTool.DEFAULT_NAME }

            assertEquals(1, runCode.size)
            assertEquals(leafCount, leaves.size)
            assertEquals(1, toolSpans.map { it.traceId }.distinct().size, "one trace for the run")
            // Each call's parent is the run_code call whose program made it.
            assertEquals(setOf(runCode.single().spanId), leaves.map { it.parentSpanId }.toSet())
        }
}
