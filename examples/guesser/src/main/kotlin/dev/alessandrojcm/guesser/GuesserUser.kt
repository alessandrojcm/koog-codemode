package dev.alessandrojcm.guesser

/**
 * The person whose number the agent guesses, as the three yes/no questions [GuesserTool] asks. Each method returns
 * whether the answer is "yes". Code mode runs a whole binary search as one program, and every question that program
 * asks still comes here, so an implementation can stand in for the user in a test (see [ScriptedGuesserUser]) or ask a
 * real one at the console.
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
