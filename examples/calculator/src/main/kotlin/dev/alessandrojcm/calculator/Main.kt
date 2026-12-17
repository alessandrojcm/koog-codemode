package dev.alessandrojcm.calculator

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.OpenCodeGo

/** The two prompts from the original notebook; the expected value is about -33.333. */
private val demoPrompts =
    listOf(
        "(10 + 20) * (5 + 5) / (2 - 11)",
        "Use tools to calculate (10 + 20) * (5 + 5) / (2 - 11). Please call all the tools at once.",
    )

/** Runs the agent in [CalculatorMode.CODE_MODE] instead of [CalculatorMode.TOOL_CALLING]. */
private const val CODE_MODE_FLAG = "--code-mode"

suspend fun main(args: Array<String>) {
    val apiKey =
        System.getenv(OpenCodeGo.API_KEY_ENV)
            ?: error("Set ${OpenCodeGo.API_KEY_ENV} (run through `mise run run`, which loads it with fnox).")
    val mode = if (args.firstOrNull() == CODE_MODE_FLAG) CalculatorMode.CODE_MODE else CalculatorMode.TOOL_CALLING
    val prompts =
        args
            .drop(if (mode == CalculatorMode.CODE_MODE) 1 else 0)
            .joinToString(" ")
            .takeIf { it.isNotBlank() }
            ?.let(::listOf)
            ?: demoPrompts

    OpenCodeGo.executor(apiKey).use { executor ->
        // In code mode the tool events include each call the program makes, after its run_code call.
        val agent =
            calculatorAgent(executor, OpenCodeGo.deepSeekV41Flash, OpenCodeGo.params, mode) {
                handleEvents {
                    onToolCallStarting { println("Tool called: ${it.toolName}, args=${it.toolArgs}") }
                    onToolCallCompleted { println("Tool result: ${it.toolName} -> ${it.toolResult ?: "(none)"}") }
                    onAgentExecutionFailed { println("Agent error: ${it.error}") }
                    onAgentCompleted { println("Final result: ${it.result ?: "(none)"}") }
                }
            }
        agent.use {
            prompts.forEach { prompt ->
                println("> $prompt")
                agent.run(prompt)
                println()
            }
        }
    }
}
