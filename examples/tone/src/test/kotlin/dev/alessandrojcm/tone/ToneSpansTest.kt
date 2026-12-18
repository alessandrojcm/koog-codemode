package dev.alessandrojcm.tone

import ai.koog.agents.features.opentelemetry.feature.OpenTelemetry
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** Koog names a tool call's span `execute_tool <tool name>`. */
private const val TOOL_SPAN_PREFIX = "execute_tool "

/**
 * Keeps every span it is given. Koog exports on [realTime] after a span ends, so a test waits for spans in real time.
 */
private class CollectingSpanExporter(
    private val realTime: CoroutineDispatcher = Dispatchers.Default,
) : SpanExporter {
    private val exported = MutableStateFlow(emptyList<SpanData>())

    suspend fun awaitSpans(predicate: (List<SpanData>) -> Boolean): List<SpanData> =
        withContext(realTime) { withTimeout(5.seconds) { exported.first(predicate) } }

    override fun export(spans: Collection<SpanData>): CompletableResultCode {
        exported.update { it + spans }
        return CompletableResultCode.ofSuccess()
    }

    override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()

    override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
}

class ToneSpansTest {
    @Test
    fun `each fan-out call gets its own span, a sibling of run_code's rather than its child`() =
        runTest {
            val sentences = sentencesOf(DEMO_DOCUMENT)
            val exporter = CollectingSpanExporter()

            val _ =
                toneAgent(
                    fanOutExecutor(DEMO_DOCUMENT, "Negative overall."),
                    mode = ToneMode.CODE_MODE,
                ) {
                    install(OpenTelemetry) {
                        addSpanExporter(exporter)
                        setShutdownOnAgentClose(true)
                    }
                }.use { it.run(DEMO_DOCUMENT) }

            val leafCount = sentences.size * Tone.entries.size
            val toolSpans =
                exporter
                    .awaitSpans { spans -> spans.count { it.name.startsWith(TOOL_SPAN_PREFIX) } >= leafCount + 1 }
                    .filter { it.name.startsWith(TOOL_SPAN_PREFIX) }
            val (runCode, leaves) = toolSpans.partition { it.name == TOOL_SPAN_PREFIX + CodeModeTool.NAME }

            assertEquals(1, runCode.size)
            assertEquals(leafCount, leaves.size)
            assertEquals(1, toolSpans.map { it.traceId }.distinct().size, "one trace for the run")
            // Nothing in the trace says which program a call belongs to: its parent is run_code's parent, the node.
            assertEquals(setOf(runCode.single().parentSpanId), leaves.map { it.parentSpanId }.toSet())
        }
}
