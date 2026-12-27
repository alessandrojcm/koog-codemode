package dev.alessandrojcm.guesser

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet

/** What a yes/no question answers, as the LLM and a code-mode program read it. */
internal const val YES = "YES"

internal const val NO = "NO"

/**
 * The three questions a number-guessing agent asks, as in Koog's Guesser notebook: whether the user's number is less
 * than, greater than, or equal to a value. Each returns [YES] or [NO]. The questions are put to [user], which a test
 * scripts and a console run answers, instead of the tools reading stdin themselves.
 */
@LLMDescription("Asks the user yes/no questions to guess the number they are thinking of")
class GuesserTool(
    private val user: GuesserUser,
) : ToolSet {
    @LLMDescription("Asks whether the user's number is STRICTLY less than the value, returning YES or NO.")
    @Tool
    fun lessThan(
        @LLMDescription("The value to compare the user's number against.") value: Int,
    ): String = user.lessThan(value).toAnswer()

    @LLMDescription("Asks whether the user's number is STRICTLY greater than the value, returning YES or NO.")
    @Tool
    fun greaterThan(
        @LLMDescription("The value to compare the user's number against.") value: Int,
    ): String = user.greaterThan(value).toAnswer()

    @LLMDescription(
        "Asks whether the user's number is EXACTLY the value, returning YES or NO. Use it once the range is tight.",
    )
    @Tool
    fun proposeNumber(
        @LLMDescription("The value to compare the user's number against.") value: Int,
    ): String = user.equalTo(value).toAnswer()
}

private fun Boolean.toAnswer(): String = if (this) YES else NO
