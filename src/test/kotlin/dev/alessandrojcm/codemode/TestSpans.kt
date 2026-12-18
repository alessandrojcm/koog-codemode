package dev.alessandrojcm.codemode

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
