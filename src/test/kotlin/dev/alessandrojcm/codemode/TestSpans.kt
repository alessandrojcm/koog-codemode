package dev.alessandrojcm.codemode

import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Koog names a tool call's span `execute_tool <tool name>`, per the GenAI semantic conventions. */
const val TOOL_SPAN_PREFIX = "execute_tool "

/** What a test reads of a span that ended, with its attribute values as strings. */
data class EndedSpan(
    val name: String,
    val traceId: String,
    val spanId: String,
    val parentSpanId: String,
    val attributes: Map<String, String>,
)

/**
 * Keeps every span as it ends, on the thread that ends it, so that every span of a run is here once the run returns.
 * Install it with `addSpanProcessor`, not an exporter with Koog's `addSpanExporter`: that puts the exporter behind the
 * OpenTelemetry Kotlin SDK's batch span processor, which queues spans in a list without a lock and can lose some of
 * many spans ending at once, such as a program's parallel calls.
 */
@OptIn(ExperimentalApi::class)
class CollectingSpanProcessor : SpanProcessor {
    private val ended = MutableStateFlow(emptyList<EndedSpan>())

    /** The spans that have ended. */
    val spans: List<EndedSpan> get() = ended.value

    override fun onEnd(span: ReadableSpan) {
        val endedSpan =
            EndedSpan(
                span.name,
                span.spanContext.traceId,
                span.spanContext.spanId,
                span.parent.spanId,
                span.attributes.mapValues { it.value.toString() },
            )
        ended.update { it + endedSpan }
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
