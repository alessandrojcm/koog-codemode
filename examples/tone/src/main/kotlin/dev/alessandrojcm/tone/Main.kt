package dev.alessandrojcm.tone

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.OpenCodeGo

/** Runs the agent in [ToneMode.CODE_MODE] instead of [ToneMode.TOOL_CALLING]. */
private const val CODE_MODE_FLAG = "--code-mode"

suspend fun main(args: Array<String>) {
    val apiKey =
        System.getenv(OpenCodeGo.API_KEY_ENV)
            ?: error("Set ${OpenCodeGo.API_KEY_ENV} (run through `mise run tone`, which loads it with fnox).")
    val mode = if (args.firstOrNull() == CODE_MODE_FLAG) ToneMode.CODE_MODE else ToneMode.TOOL_CALLING
    val document =
        args
            .drop(if (mode == ToneMode.CODE_MODE) 1 else 0)
            .joinToString(" ")
            .takeIf { it.isNotBlank() }
            ?: DEMO_DOCUMENT

    OpenCodeGo.executor(apiKey).use { executor ->
        // In code mode the tool events include each call the program makes, after its run_code call.
        val agent =
            toneAgent(executor, OpenCodeGo.deepSeekV41Flash, OpenCodeGo.params, mode) {
                handleEvents {
                    onToolCallStarting { println("Tool called: ${it.toolName}, args=${it.toolArgs}") }
                    onToolCallCompleted {
                        println("Tool result: ${it.toolName} -> ${preview(it.toolResult?.toString())}")
                    }
                    onAgentExecutionFailed { println("Agent error: ${it.error}") }
                    onAgentCompleted { println("Final result: ${it.result ?: "(none)"}") }
                }
            }
        agent.use {
            println("> $document")
            agent.run(document)
        }
    }
}

/** A tool result preview short enough for a live run's log, so structured results stay readable. */
private fun preview(result: String?): String = result?.take(RESULT_PREVIEW) ?: "(none)"

private const val RESULT_PREVIEW = 120
