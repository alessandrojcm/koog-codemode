package dev.alessandrojcm.guesser

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.CodeModeLimits
import dev.alessandrojcm.codemode.CodeModeTool

/** The default upper bound of the number the user is thinking of: 1..[DEFAULT_RANGE], as in the notebook. */
const val DEFAULT_RANGE = 100

/**
 * Enough iterations for a run even when the model's program fails a few times and it rewrites it: a code-mode run
 * that works takes two or three node runs, whatever the size of the search.
 */
private const val MAX_AGENT_ITERATIONS = 50

/**
 * Code mode over [guesserTool]'s questions: programs call them as `tools.greaterThan({ value })` and so on. Only their
 * descriptors are taken; the agent's registry must hold the same tools for the environment to run them.
 */
fun guesserCodeModeTool(
    guesserTool: GuesserTool,
    limits: CodeModeLimits = CodeModeLimits(),
): CodeModeTool = CodeModeTool(guesserTool.asTools().map { it.descriptor }, limits)

/**
 * How a game is played: the user's number is between 1 and [range]; the LLM samples with [params].
 *
 * [codeModeLimits] bound each program. Their default timeout is wall-clock time and counts the time the user takes to
 * answer, so a person answering at the console needs other limits: see [CONSOLE_LIMITS].
 */
data class GuesserGame(
    val range: Int = DEFAULT_RANGE,
    val params: LLMParams = LLMParams(temperature = 0.0),
    val codeModeLimits: CodeModeLimits = CodeModeLimits(),
)

/**
 * Limits for a game against a person, who may take any time to answer: no timeout, since it would count their
 * thinking; instead a slice stops a program that computes for 10 seconds between two answers, as a loop that never
 * asks does, and a cap on tool calls stops one that keeps asking. A binary search of 1..2^99 asks 100 questions.
 */
val CONSOLE_LIMITS: CodeModeLimits =
    CodeModeLimits(timeout = null, slice = CodeModeLimits.DEFAULT_TIMEOUT, maxToolCalls = 100)

/** A code-mode agent that guesses [user]'s number in [game]'s range by binary search, as one program. */
fun guesserAgent(
    promptExecutor: PromptExecutor,
    model: LLModel,
    user: GuesserUser,
    game: GuesserGame = GuesserGame(),
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    // The question tools run in the environment when a program calls them; the LLM sees only run_code, so it must
    // write the whole search rather than ask one question per turn.
    val guesserTool = GuesserTool(user)
    val codeMode = guesserCodeModeTool(guesserTool, game.codeModeLimits)
    val agentConfig =
        AIAgentConfig(
            prompt = prompt("guesser", game.params) { system(systemPrompt(game.range)) },
            model = model,
            maxAgentIterations = MAX_AGENT_ITERATIONS,
        )
    return AIAgent(
        promptExecutor = promptExecutor,
        agentConfig = agentConfig,
        strategy = guesserCodeModeStrategy(codeMode),
        toolRegistry =
            ToolRegistry {
                tools(guesserTool)
                tool(codeMode)
            },
        installFeatures = installFeatures,
    )
}

/**
 * Tells the model the range to search and to do the whole search in one [CodeModeTool] program: binary-search with
 * the lessThan/greaterThan tools, confirm with proposeNumber, and return the number.
 */
internal fun systemPrompt(range: Int): String =
    """
    You are a number guessing agent. The user has chosen a whole number between 1 and $range, inclusive.

    Do all of the guessing in one program for the ${CodeModeTool.NAME} tool:
    binary-search the number by asking the lessThan and greaterThan tools, which answer YES or NO, then confirm it
    with the proposeNumber tool, and return the number as the program's result. Use the tools for every question;
    do not guess with JavaScript alone.
    """.trimIndent()
