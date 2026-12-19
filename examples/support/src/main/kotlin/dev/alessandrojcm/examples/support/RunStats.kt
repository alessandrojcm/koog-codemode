package dev.alessandrojcm.examples.support

import ai.koog.agents.features.eventHandler.feature.EventHandlerConfig
import ai.koog.prompt.message.MessagePart
import dev.alessandrojcm.codemode.CodeModeTool
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * What one agent run took, from Koog's events: its LLM calls with their tokens, the tool calls the LLM asked for,
 * and every tool that ran, including those a code-mode program called. Updated from concurrent tool calls.
 */
class RunStats {
    private val llmCalls = AtomicInteger()
    private val inputTokens = AtomicLong()
    private val outputTokens = AtomicLong()
    private val llmToolCalls = AtomicInteger()
    private val toolRuns = ConcurrentHashMap<String, Int>()

    val llmCallCount: Int get() = llmCalls.get()
    val inputTokenCount: Long get() = inputTokens.get()
    val outputTokenCount: Long get() = outputTokens.get()

    /** Tool calls in the LLM's responses: what it had to write out and wait for. */
    val llmToolCallCount: Int get() = llmToolCalls.get()

    /** Every tool that ran, by name. */
    val toolRunsByName: Map<String, Int> get() = toolRuns.toSortedMap()

    /** How many tools ran in all, whether the LLM called them or a program did. */
    val toolRunCount: Int get() = toolRuns.values.sum()

    /** How many tools ran other than `run_code` programs, whether the LLM called them or a program did. */
    val leafToolRunCount: Int get() = toolRuns.entries.filter { it.key != CodeModeTool.DEFAULT_NAME }.sumOf { it.value }

    /** How many `run_code` programs the LLM wrote and ran. */
    val programCount: Int get() = toolRuns[CodeModeTool.DEFAULT_NAME] ?: 0

    /** Updates this from the agent's events. */
    fun record(events: EventHandlerConfig) {
        events.onLLMCallCompleted { event ->
            val response = event.response ?: return@onLLMCallCompleted
            llmCalls.incrementAndGet()
            inputTokens.addAndGet(response.metaInfo.inputTokensCount?.toLong() ?: 0)
            outputTokens.addAndGet(response.metaInfo.outputTokensCount?.toLong() ?: 0)
            llmToolCalls.addAndGet(response.parts.count { it is MessagePart.Tool.Call })
        }
        events.onToolCallStarting { event -> toolRuns.merge(event.toolName, 1, Int::plus) }
    }
}
