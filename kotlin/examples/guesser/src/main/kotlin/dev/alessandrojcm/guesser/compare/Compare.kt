package dev.alessandrojcm.guesser.compare

import dev.alessandrojcm.examples.support.Comparison
import dev.alessandrojcm.guesser.DEFAULT_RANGE
import dev.alessandrojcm.guesser.GuesserMode
import dev.alessandrojcm.guesser.measuredRun

/** The scripted user's number, as in an unattended `Main` run. */
private const val SECRET = 42

/**
 * Guesses [SECRET] in 1..[DEFAULT_RANGE] against a scripted user `args[0]` times (default once) in each [GuesserMode],
 * or only in the modes named by the remaining arguments, one run at a time. A run is correct when the agent confirmed
 * the secret with `proposeNumber` and its answer names it.
 */
suspend fun main(args: Array<String>) {
    val task = "Guess the scripted secret $SECRET between 1 and $DEFAULT_RANGE with yes/no questions."
    Comparison(GuesserMode.entries).run(args, task, ::println) { executor, llm, mode ->
        measuredRun(executor, SECRET, DEFAULT_RANGE, mode, llm)
    }
}
