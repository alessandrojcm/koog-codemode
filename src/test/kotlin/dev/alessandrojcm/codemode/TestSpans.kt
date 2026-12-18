package dev.alessandrojcm.codemode

import io.opentelemetry.kotlin.ExperimentalApi
import io.opentelemetry.kotlin.context.Context
import io.opentelemetry.kotlin.export.OperationResultCode
import io.opentelemetry.kotlin.tracing.export.SpanProcessor
import io.opentelemetry.kotlin.tracing.model.ReadWriteSpan
import io.opentelemetry.kotlin.tracing.model.ReadableSpan
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.seconds

/** Koog names a tool call's span `execute_tool <tool name>`, per the GenAI semantic conventions. */
const val TOOL_SPAN_PREFIX = "execute_tool "

/** Keeps every span it is given. Koog's span processors export on `Dispatchers.Default`, after a span ends. */
class CollectingSpanExporter(
    private val realTime: CoroutineDispatcher = Dispatchers.Default,
) : SpanExporter {
    private val exported = MutableStateFlow(emptyList<SpanData>())

    /** Waits, in real time, until the spans exported so far satisfy [predicate]. */
    suspend fun awaitSpans(predicate: (List<SpanData>) -> Boolean): List<SpanData> =
        withContext(realTime) { withTimeout(5.seconds) { exported.first(predicate) } }

    override fun export(spans: Collection<SpanData>): CompletableResultCode {
        exported.update { it + spans }
        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

/** What a test reads of a span that ended. */
data class EndedSpan(
    val name: String,
    val spanId: String,
    val parentSpanId: String,
)

/**
 * Keeps every span as it ends, on the thread that ends it, so that every span of a run is here once the run returns.
 * Unlike [CollectingSpanExporter] behind Koog's `addSpanExporter`, it loses none of many spans ending at once: the
 * OpenTelemetry Kotlin SDK's batch span processor queues them in a list without a lock.
 */
@OptIn(ExperimentalApi::class)
class CollectingSpanProcessor : SpanProcessor {
    private val ended = MutableStateFlow(emptyList<EndedSpan>())

    /** The spans that have ended. */
    val spans: List<EndedSpan> get() = ended.value

    override fun onEnd(span: ReadableSpan) {
        val endedSpan = EndedSpan(span.name, span.spanContext.spanId, span.parent.spanId)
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
