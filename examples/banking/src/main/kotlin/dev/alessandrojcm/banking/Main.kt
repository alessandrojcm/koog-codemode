package dev.alessandrojcm.banking

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.OpenCodeGo

/** The notebook's transfer and analysis prompts, run through the routing graph. */
internal val demoPrompts: List<String> =
    listOf(
        "Send 25 euros to Alice for concert tickets.",
        "How much have I spent on restaurants this month?",
    )

/** Runs the banking agent against OpenCode Go on the request in [args], or on [demoPrompts]. */
suspend fun main(args: Array<String>) {
    val prompts = args.joinToString(" ").takeIf { it.isNotBlank() }?.let(::listOf) ?: demoPrompts
    OpenCodeGo.executor(OpenCodeGo.apiKey()).use { executor ->
        runDemo(executor, OpenCodeGo.hy4Flash, OpenCodeGo.defaultReasoningParams, prompts)
    }
}

/**
 * Runs each of [prompts] through one banking agent, printing every tool call (the `run_code` call, whose arguments are
 * the program, and the calls its program makes), the transfers applied, and the answers. Returns the answers.
 */
internal suspend fun runDemo(
    executor: PromptExecutor,
    model: LLModel,
    params: LLMParams,
    prompts: List<String>,
): List<String> {
    val payments = Payments()
    val agent =
        bankingAgent(executor, model, params, payments) {
            handleEvents {
                onLLMCallCompleted { println("LLM call completed (${it.response?.parts?.size ?: 0} parts)") }
                onToolCallStarting { println("Tool called: ${it.toolName}, args=${it.toolArgs}") }
                onToolCallCompleted { println("Tool result: ${it.toolName} -> ${it.toolResult ?: "(none)"}") }
                onToolCallFailed { println("Tool failed: ${it.toolName} -> ${it.message}") }
                onAgentExecutionFailed { println("Agent error: ${it.error}") }
            }
        }
    return agent.use {
        prompts.map { prompt ->
            println("> $prompt")
            agent.run(prompt).also { answer ->
                println("Answer: $answer")
                println("Transfers applied so far: ${payments.applied}")
                println()
            }
        }
    }
}
