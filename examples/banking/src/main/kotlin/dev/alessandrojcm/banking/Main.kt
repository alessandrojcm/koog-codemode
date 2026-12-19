package dev.alessandrojcm.banking

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.GoModel
import dev.alessandrojcm.examples.support.OpenCodeGo

/** Runs the agent in [BankingMode.TOOL_CALLING] instead of [BankingMode.CODE_MODE]. */
private const val TOOL_CALLING_FLAG = "--tool-calling"

/** The notebook's transfer and analysis prompts, run through the routing graph. */
internal val demoPrompts: List<String> =
    listOf(
        "Send 25 euros to Alice for concert tickets.",
        "How much have I spent on restaurants this month?",
    )

/**
 * Runs the banking agent against OpenCode Go on the request in [args], or on [demoPrompts]: in code mode, or with plain
 * tool calling when the first argument is `--tool-calling`.
 */
suspend fun main(args: Array<String>) {
    val mode = if (args.firstOrNull() == TOOL_CALLING_FLAG) BankingMode.TOOL_CALLING else BankingMode.CODE_MODE
    val request = args.drop(if (mode == BankingMode.TOOL_CALLING) 1 else 0).joinToString(" ")
    val prompts = request.takeIf { it.isNotBlank() }?.let(::listOf) ?: demoPrompts
    OpenCodeGo.executor(OpenCodeGo.apiKey()).use { executor ->
        val llm = OpenCodeGo.live(OpenCodeGo.hy4Flash)
        runDemo(executor, llm, prompts, mode)
    }
}

/**
 * Runs each of [prompts] through one banking agent in [mode], printing every tool call (in code mode, the code-mode
 * tool's call, whose arguments are the program, and the calls its program makes), the transfers applied, and the
 * answers. Returns the answers.
 */
internal suspend fun runDemo(
    executor: PromptExecutor,
    llm: GoModel,
    prompts: List<String>,
    mode: BankingMode = BankingMode.CODE_MODE,
): List<String> {
    val payments = Payments()
    val agent =
        bankingAgent(executor, llm, payments, mode) {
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
