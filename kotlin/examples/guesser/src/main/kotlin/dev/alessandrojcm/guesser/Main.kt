package dev.alessandrojcm.guesser

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeLimits
import dev.alessandrojcm.examples.support.GoModel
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

/** Play in [GuesserMode.TOOL_CALLING], one question per LLM round trip, instead of [GuesserMode.CODE_MODE]. */
private const val TOOL_CALLING_FLAG = "--tool-calling"

private val FLAGS = setOf(CONSOLE_FLAG, TOOL_CALLING_FLAG)

/** The default secret for an unattended run. */
private const val DEFAULT_SECRET = 42

/** The model live runs use, and its parameters: hy4-flash, unless `OPENCODE_GO_MODEL` picks another model. */
private val LIVE_LLM: GoModel = OpenCodeGo.live(OpenCodeGo.hy4Flash)
internal val LIVE_MODEL: LLModel = LIVE_LLM.model
internal val LIVE_PARAMS: LLMParams = LIVE_LLM.params

/**
 * `[--console] [--tool-calling] [secret] [range]`: guesses [secret][DEFAULT_SECRET] between 1 and
 * [range][DEFAULT_RANGE] against OpenCode Go, or a number a person at the console has in mind. Code mode by default;
 * `--tool-calling` plays the same game with the LLM asking one question per round trip, as Koog's notebook does.
 */
suspend fun main(args: Array<String>) {
    val apiKey = OpenCodeGo.apiKey()
    val flags = args.takeWhile { it in FLAGS }.toSet()
    val console = CONSOLE_FLAG in flags
    val mode = if (TOOL_CALLING_FLAG in flags) GuesserMode.TOOL_CALLING else GuesserMode.CODE_MODE
    val positional = args.drop(flags.size)
    val secret = positional.getOrNull(0)?.toIntOrNull() ?: DEFAULT_SECRET
    val range = positional.getOrNull(1)?.toIntOrNull() ?: DEFAULT_RANGE
    val user = if (console) ConsoleGuesserUser() else ScriptedGuesserUser(secret)
    println(
        "Guessing the number of ${if (console) "a human" else "the scripted secret $secret"}, between 1 and $range, " +
            "in ${mode.name}.",
    )

    OpenCodeGo.executor(apiKey).use { executor ->
        // The default timeout counts the time a person takes to answer, so a console run is bounded otherwise.
        val limits = if (console) CONSOLE_LIMITS else CodeModeLimits()
        play(executor, user, GuesserGame(range, LIVE_PARAMS, limits, mode))
    }
}

/**
 * Plays one game on [executor] with the live model, printing every tool call, including those a program makes, and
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
