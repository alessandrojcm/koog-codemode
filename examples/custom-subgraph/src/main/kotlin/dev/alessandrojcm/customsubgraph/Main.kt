package dev.alessandrojcm.customsubgraph

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.examples.support.OpenCodeGo

/** Runs the research subgraph in [ResearchMode.TOOL_CALLING] instead of [ResearchMode.CODE_MODE]. */
private const val TOOL_CALLING_FLAG = "--tool-calling"

suspend fun main(args: Array<String>) {
    val mode = if (args.firstOrNull() == TOOL_CALLING_FLAG) ResearchMode.TOOL_CALLING else ResearchMode.CODE_MODE
    val topic =
        args
            .drop(if (mode == ResearchMode.TOOL_CALLING) 1 else 0)
            .joinToString(" ")
            .ifBlank { DEFAULT_TOPIC }
    println("Start research on a provided topic: '$topic' ($mode)")

    val llm = OpenCodeGo.live(OpenCodeGo.hy4Flash)
    OpenCodeGo.executor(OpenCodeGo.apiKey()).use { executor ->
        val agent =
            researchAssistant(executor, llm, mode) {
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
