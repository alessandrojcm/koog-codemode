package dev.alessandrojcm.guesser

import java.util.concurrent.atomic.AtomicBoolean

/**
 * The person whose number the agent guesses, as the three yes/no questions [GuesserTool] asks. Each method returns
 * whether the answer is "yes". Whether the LLM asks each question itself or code mode runs the whole binary search as
 * one program, every question comes here, so an implementation can stand in for the user in a test (see
 * [ScriptedGuesserUser]) or ask a real one at the console.
 */
interface GuesserUser {
    /** Whether the number the user is thinking of is strictly less than [value]. */
    fun lessThan(value: Int): Boolean

    /** Whether the number the user is thinking of is strictly greater than [value]. */
    fun greaterThan(value: Int): Boolean

    /** Whether the number the user is thinking of is exactly [value]. */
    fun equalTo(value: Int): Boolean
}

/**
 * A [GuesserUser] that answers from a fixed [secret], so a test or an unattended run plays a deterministic opponent:
 * every question is answered as the user who really picked [secret] would. Stateless, so the program may ask its
 * questions in any order, or several at once, and still get coherent answers.
 */
class ScriptedGuesserUser(
    private val secret: Int,
) : GuesserUser {
    override fun lessThan(value: Int): Boolean = secret < value

    override fun greaterThan(value: Int): Boolean = secret > value

    override fun equalTo(value: Int): Boolean = secret == value
}

/**
 * A [ScriptedGuesserUser] of [secret] that remembers whether the agent confirmed the secret: whether it asked
 * `proposeNumber` with the secret, the only question the user answers YES that names the number.
 */
class ConfirmingUser(
    private val secret: Int,
) : GuesserUser by ScriptedGuesserUser(secret) {
    private val confirmed = AtomicBoolean()

    /** Whether the agent has proposed [secret]. */
    val wasConfirmed: Boolean get() = confirmed.get()

    override fun equalTo(value: Int): Boolean = (value == secret).also { if (it) confirmed.set(true) }
}
