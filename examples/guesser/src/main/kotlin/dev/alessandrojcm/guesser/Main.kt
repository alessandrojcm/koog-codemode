package dev.alessandrojcm.guesser

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeLimits
import dev.alessandrojcm.examples.support.OpenCodeGo

/**
 * Asks a real user at the console; the interactive counterpart to [ScriptedGuesserUser]. Here rather than in a file of
 * its own because only the examples' Main.kt may write to stdout.
 */
private class ConsoleGuesserUser : GuesserUser {
    override fun lessThan(value: Int): Boolean = confirm("Is your number less than $value?")

    override fun greaterThan(value: Int): Boolean = confirm("Is your number greater than $value?")

    override fun equalTo(value: Int): Boolean = confirm("Is your number $value?")

    private fun confirm(question: String): Boolean {
        print("$question [Y/n]: ")
        val answer = readln().trim().lowercase()
        return when (answer) {
            "", "y", "yes" -> {
                true
            }

            "n", "no" -> {
                false
            }

            else -> {
                println("Please answer y or n.")
                confirm(question)
            }
        }
    }
}

/** The prompt the agent is asked once the user has a number in mind, as in the notebook. */
internal const val START_PROMPT = "start"

/** Run interactively with [ConsoleGuesserUser] instead of a scripted secret. */
private const val CONSOLE_FLAG = "--console"

/** The default secret for an unattended run. */
private const val DEFAULT_SECRET = 42

/** The model live runs use, and its parameters: hy4-flash accepts only reasoning effort none or high. */
internal val LIVE_MODEL: LLModel = OpenCodeGo.hy4Flash
internal val LIVE_PARAMS: LLMParams = OpenCodeGo.defaultReasoningParams

/**
 * `[--console] [secret] [range]`: guesses [secret][DEFAULT_SECRET] between 1 and [range][DEFAULT_RANGE] against
 * OpenCode Go, or a number a person at the console has in mind.
 */
suspend fun main(args: Array<String>) {
    val apiKey = OpenCodeGo.apiKey()
    val console = args.firstOrNull() == CONSOLE_FLAG
    val positional = args.drop(if (console) 1 else 0)
    val secret = positional.getOrNull(0)?.toIntOrNull() ?: DEFAULT_SECRET
    val range = positional.getOrNull(1)?.toIntOrNull() ?: DEFAULT_RANGE
    val user = if (console) ConsoleGuesserUser() else ScriptedGuesserUser(secret)
    println(
        "Guessing the number of ${if (console) "a human" else "the scripted secret $secret"}, between 1 and $range.",
    )

    OpenCodeGo.executor(apiKey).use { executor ->
        // The default timeout counts the time a person takes to answer, so a console run is bounded otherwise.
        val limits = if (console) CONSOLE_LIMITS else CodeModeLimits()
        play(executor, user, GuesserGame(range, LIVE_PARAMS, limits))
    }
}

/**
 * Plays one game on [executor] with the live model, printing every tool call, including those the program makes, and
 * returns the agent's answer. A test runs it on a mock executor.
 */
internal suspend fun play(
    executor: PromptExecutor,
    user: GuesserUser,
    game: GuesserGame,
): String =
    guesserAgent(executor, LIVE_MODEL, user, game) {
        handleEvents {
            onToolCallStarting { println("Tool called: ${it.toolName}, args=${it.toolArgs}") }
            onToolCallCompleted { println("Tool result: ${it.toolName} -> ${it.toolResult ?: "(none)"}") }
            onLLMCallCompleted { event ->
                val usage = event.response?.metaInfo
                println("LLM call: ${usage?.inputTokensCount ?: "?"} in, ${usage?.outputTokensCount ?: "?"} out")
            }
            onAgentExecutionFailed { println("Agent error: ${it.error}") }
            onAgentCompleted { println("Final result: ${it.result ?: "(none)"}") }
        }
    }.use { it.run(START_PROMPT) }
