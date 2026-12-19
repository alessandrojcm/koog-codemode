package dev.alessandrojcm.guesser

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.utils.io.use
import dev.alessandrojcm.examples.support.GoModel
import dev.alessandrojcm.examples.support.MeasuredRun
import dev.alessandrojcm.examples.support.Outcome
import dev.alessandrojcm.examples.support.measureRun

/**
 * Whether a game against [secret] ended well: the agent [confirmed] the secret with `proposeNumber`, and its [answer]
 * names it. Both are needed, so neither an answer that guesses without confirming nor a confirmation the answer then
 * misreports counts. The same check for both modes.
 */
fun guessedCorrectly(
    answer: String,
    secret: Int,
    confirmed: Boolean,
): Boolean = confirmed && Regex("""(?<![\d.-])$secret(?!\d|\.\d)""").containsMatchIn(answer)

/**
 * Plays one game against the scripted [secret] in 1..[range] in [mode] on [executor] with [llm], and measures it.
 * `Compare`'s run.
 */
suspend fun measuredRun(
    executor: PromptExecutor,
    secret: Int,
    range: Int,
    mode: GuesserMode,
    llm: GoModel,
): MeasuredRun =
    measureRun { stats ->
        val user = ConfirmingUser(secret)
        guesserAgent(executor, llm.model, user, GuesserGame(range, llm.params, mode = mode)) {
            handleEvents { stats.record(this) }
        }.use { agent ->
            val answer = agent.run(START_PROMPT)
            Outcome(answer, guessedCorrectly(answer, secret, user.wasConfirmed))
        }
    }
