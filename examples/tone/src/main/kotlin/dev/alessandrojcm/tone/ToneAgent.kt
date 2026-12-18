package dev.alessandrojcm.tone

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.agentInput
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.CodeModeLimits
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.ProgramInput
import dev.alessandrojcm.codemode.codeModeStrategy

/**
 * Enough iterations for the tool-calling path to analyse a long document: each sentence needs a round trip, and a
 * sentence with all three tones takes three tool calls.
 */
private const val MAX_AGENT_ITERATIONS = 400

/** The task, which both modes share: what to analyse and what to answer with. */
private const val TASK =
    "You are a tone analyst. Split the user's document into sentences, and analyse every sentence with all three " +
        "tone tools (positive, negative, neutral). A sentence's tone is the one whose tool returns `matched: true`. " +
        "Answer with the number of positive, negative and neutral sentences, the most negative sentences, and the " +
        "document's overall tone, the most common one."

/** How the agent analyses a document's tone. */
enum class ToneMode(
    val systemPrompt: String,
) {
    /** The LLM calls the tone tools itself, as the notebook does. */
    TOOL_CALLING(TASK),

    /**
     * The LLM writes one program for [CodeModeTool], which fans out to the tone tools and aggregates. The program
     * reads the document's sentences from its inputs ([SENTENCES]), so the LLM never copies them into it.
     */
    CODE_MODE(
        "$TASK Do all the analysis in a single program for the ${CodeModeTool.DEFAULT_NAME} tool. The document is " +
            "already split into sentences for you in `inputs.${SENTENCES_INPUT}`: read them from there, and don't " +
            "write them into the program. Call the tools for every sentence together with `Promise.all`, aggregate " +
            "their results in the program, and return the summary as an object. Then answer from that object.",
    ),
}

/** The name of the input that holds the document's sentences. */
const val SENTENCES_INPUT = "sentences"

/**
 * The document's sentences, from the agent's input, as programs read them in `inputs.sentences`: the LLM never retypes
 * the document, which costs output tokens and risks changing it.
 */
val SENTENCES: ProgramInput =
    ProgramInput<List<String>>(SENTENCES_INPUT, "The document's sentences, in order.") { context ->
        sentencesOf(context.agentInput<String>())
    }

/**
 * Code mode over the tone tools: programs call them as `tools.positive_tone_analyzer({ text })` and so on, bounded by
 * [limits], and read the document's sentences as `inputs.sentences`.
 */
fun toneCodeModeTool(
    tools: ToneTools = ToneTools(),
    limits: CodeModeLimits = CodeModeLimits(),
): CodeModeTool = CodeModeTool(tools.asTools(), limits, inputs = listOf(SENTENCES))

/** The model an agent calls, with the parameters of its requests. */
class LlmSetup(
    val model: LLModel,
    val params: LLMParams,
)

/**
 * The tone agent in [mode], calling [llm]; keep its temperature low so the fan-out plan is deterministic. [toneTools]
 * are the tools it runs.
 */
fun toneAgent(
    promptExecutor: PromptExecutor,
    mode: ToneMode = ToneMode.TOOL_CALLING,
    toneTools: ToneTools = ToneTools(),
    llm: LlmSetup = LIVE_LLM,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> =
    when (mode) {
        ToneMode.TOOL_CALLING -> {
            agent(promptExecutor, mode, llm, toneStrategy to ToolRegistry { tools(toneTools) }, installFeatures)
        }

        ToneMode.CODE_MODE -> {
            toneCodeModeAgent(promptExecutor, toneTools, llm = llm, installFeatures = installFeatures)
        }
    }

/** The tone agent in [ToneMode.CODE_MODE], as [toneAgent] makes it, with its programs bounded by [limits]. */
fun toneCodeModeAgent(
    promptExecutor: PromptExecutor,
    toneTools: ToneTools = ToneTools(),
    limits: CodeModeLimits = CodeModeLimits(),
    llm: LlmSetup = LIVE_LLM,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val codeMode = toneCodeModeTool(toneTools, limits)
    val graph = codeModeStrategy(codeMode, "tone-code-mode") to codeMode.toolRegistry
    return agent(promptExecutor, ToneMode.CODE_MODE, llm, graph, installFeatures)
}

private fun agent(
    promptExecutor: PromptExecutor,
    mode: ToneMode,
    llm: LlmSetup,
    graph: Pair<AIAgentGraphStrategy<String, String>, ToolRegistry>,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit,
): GraphAIAgent<String, String> {
    val agentConfig =
        AIAgentConfig(
            prompt = prompt("tone", llm.params) { system(mode.systemPrompt) },
            model = llm.model,
            maxAgentIterations = MAX_AGENT_ITERATIONS,
        )
    return AIAgent(
        promptExecutor = promptExecutor,
        agentConfig = agentConfig,
        strategy = graph.first,
        toolRegistry = graph.second,
        installFeatures = installFeatures,
    )
}
