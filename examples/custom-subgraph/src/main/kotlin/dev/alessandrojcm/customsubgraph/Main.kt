package dev.alessandrojcm.customsubgraph

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.examples.support.OpenCodeGo

/** Koog's example's default topic, which the canned search results cover. */
private const val DEFAULT_TOPIC = "the history of artificial intelligence"

suspend fun main(args: Array<String>) {
    val topic = args.joinToString(" ").ifBlank { DEFAULT_TOPIC }
    println("Start research on a provided topic: '$topic'")

    OpenCodeGo.executor(OpenCodeGo.apiKey()).use { executor ->
        val agent =
            researchAssistant(executor, OpenCodeGo.hy4Flash, OpenCodeGo.defaultReasoningParams) {
                handleEvents {
                    onSubgraphExecutionStarting { println("== Subgraph ${it.subgraph.name}") }
                    onLLMCallStarting { println("LLM call, offered tools: ${it.tools.map { tool -> tool.name }}") }
                    onToolCallStarting { event ->
                        if (event.toolName == CodeModeTool.DEFAULT_NAME) {
                            println("Program:\n${event.toolArgs}")
                        } else {
                            println("Tool called: ${event.toolName}, args=${event.toolArgs}")
                        }
                    }
                    onToolCallCompleted { println("Tool result: ${it.toolName} -> ${it.toolResult ?: "(none)"}") }
                    onAgentExecutionFailed { println("Agent error: ${it.error}") }
                }
            }
        val summary = agent.use { it.run(topic) }
        println("Summary:\n$summary")
    }
}
