package dev.alessandrojcm.guesser

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.singleRunStrategy
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.CodeModeLimits
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeStrategy

/** The default upper bound of the number the user is thinking of: 1..[DEFAULT_RANGE], as in the notebook. */
const val DEFAULT_RANGE = 100

/**
 * Enough iterations for either mode. A code-mode run that works takes two or three node runs, whatever the size of the
 * search, and this leaves room for the model to rewrite a failed program many times. A tool-calling run takes two node
 * runs per question (run the tool, send its result back): a search of 1..100 asks about eight questions, so 16 or so,
 * and this leaves room for a model that asks a few times as many, or for a person's longer range at the console.
 */
private const val MAX_AGENT_ITERATIONS = 200

/** The game, which both modes share: what the user has done and how to find their number. */
private fun task(range: Int): String =
    """
    You are a number guessing agent. The user has chosen a whole number between 1 and $range, inclusive.
    Binary-search the number by asking the lessThan and greaterThan tools, which answer YES or NO, then confirm it
    with the proposeNumber tool. Use the tools for every question; do not guess without asking.
    """.trimIndent()

/** How the agent asks its questions. */
enum class GuesserMode(
    private val instructions: String,
) {
    /**
     * The LLM calls the question tools itself, one question per round trip, as Koog's Guesser notebook does with its
     * default strategy, [singleRunStrategy].
     */
    TOOL_CALLING(
        "Ask one question per tool call and wait for its answer before you choose the next value. Once the number " +
            "is confirmed, answer with it.",
    ),

    /** The LLM writes the whole search as one program for [CodeModeTool], which asks every question. */
    CODE_MODE(
        "Do all of the guessing in one program for the ${CodeModeTool.DEFAULT_NAME} tool, and return the number as " +
            "the program's result. Then answer with it.",
    ),
    ;

    /** The system prompt for a game in 1..[range]: the shared task, then how this mode asks. */
    fun systemPrompt(range: Int): String = "${task(range)}\n\n$instructions"
}

/** Code mode over [guesserTool]'s questions: programs call them as `tools.greaterThan({ value })` and so on. */
fun guesserCodeModeTool(
    guesserTool: GuesserTool,
    limits: CodeModeLimits = CodeModeLimits(),
): CodeModeTool = CodeModeTool(guesserTool.asTools(), limits)

/**
 * How a game is played: the user's number is between 1 and [range]; the LLM samples with [params] and asks its
 * questions in [mode].
 *
 * [codeModeLimits] bound each program. Their default timeout is wall-clock time and counts the time the user takes to
 * answer, so a person answering at the console needs other limits: see [CONSOLE_LIMITS].
 */
data class GuesserGame(
    val range: Int = DEFAULT_RANGE,
    val params: LLMParams = LLMParams(temperature = 0.0),
    val codeModeLimits: CodeModeLimits = CodeModeLimits(),
    val mode: GuesserMode = GuesserMode.CODE_MODE,
)

/**
 * Limits for a game against a person, who may take any time to answer: no timeout, since it would count their
 * thinking; instead a slice stops a program that computes for 10 seconds between two answers, as a loop that never
 * asks does, and a cap on tool calls stops one that keeps asking. A binary search of 1..2^99 asks 100 questions.
 */
val CONSOLE_LIMITS: CodeModeLimits =
    CodeModeLimits(timeout = null, slice = CodeModeLimits.DEFAULT_TIMEOUT, maxToolCalls = 100)

/**
 * An agent that guesses [user]'s number in [game]'s range by binary search, in [game]'s mode: one question per LLM
 * round trip, or the whole search as one program.
 */
fun guesserAgent(
    promptExecutor: PromptExecutor,
    model: LLModel,
    user: GuesserUser,
    game: GuesserGame = GuesserGame(),
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val guesserTool = GuesserTool(user)
    val (strategy, toolRegistry) =
        when (game.mode) {
            // The LLM sees the three questions and asks them one at a time, Koog running each between its turns.
            GuesserMode.TOOL_CALLING -> {
                singleRunStrategy() to ToolRegistry { tools(guesserTool) }
            }

            // The question tools run in the environment when a program calls them; the LLM sees only run_code, so it
            // must write the whole search rather than ask one question per turn.
            GuesserMode.CODE_MODE -> {
                val codeMode = guesserCodeModeTool(guesserTool, game.codeModeLimits)
                codeModeStrategy(codeMode, "guesser-code-mode") to codeMode.toolRegistry
            }
        }
    val agentConfig =
        AIAgentConfig(
            prompt = prompt("guesser", game.params) { system(game.mode.systemPrompt(game.range)) },
            model = model,
            maxAgentIterations = MAX_AGENT_ITERATIONS,
        )
    return AIAgent(
        promptExecutor = promptExecutor,
        agentConfig = agentConfig,
        strategy = strategy,
        toolRegistry = toolRegistry,
        installFeatures = installFeatures,
    )
}
