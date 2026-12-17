package dev.alessandrojcm.tone

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.CodeModeTool

/**
 * Enough iterations for the tool-calling path to analyse a long document: each sentence needs a round trip, and a
 * sentence with all three tones takes three tool calls.
 */
private const val MAX_AGENT_ITERATIONS = 400

/** How the agent analyses a document's tone. */
enum class ToneMode(
    val systemPrompt: String,
) {
    /** The LLM calls the tone tools itself, as the notebook does. */
    TOOL_CALLING(
        "You are a tone analyst. Split the user's document into sentences, and for every sentence call all three " +
            "tone tools (positive, negative, neutral). Then answer with the counts of positive, negative and neutral " +
            "sentences, the most negative sentences, and the document's overall tone.",
    ),

    /** The LLM writes one program for [CodeModeTool], which fans out to the tone tools. */
    CODE_MODE(
        "You are a tone analyst. Do all the analysis by writing a single program for the ${CodeModeTool.NAME} tool: " +
            "embed the document's sentences as a JavaScript array, and for every sentence call all three tone tools " +
            "with `Promise.all`. The tools return objects with `score` and `matched` fields. Aggregate them in the " +
            "program and return an object with the counts of positive, negative and neutral sentences, the most " +
            "negative sentences, and the document's overall tone. Then answer with that result.",
    ),
}

/** The tone tools. */
val toneToolRegistry: ToolRegistry =
    ToolRegistry {
        tools(ToneTools())
    }

/** Code mode over the tone tools: programs call them as `tools.positive_tone_analyzer({ text })` and so on. */
fun toneCodeModeTool(): CodeModeTool = CodeModeTool(ToneTools().asTools().map { it.descriptor })

/** Keep the temperature in [params] low so the fan-out plan is deterministic. */
fun toneAgent(
    promptExecutor: PromptExecutor,
    model: LLModel,
    params: LLMParams = LLMParams(temperature = 0.0),
    mode: ToneMode = ToneMode.TOOL_CALLING,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val agentConfig =
        AIAgentConfig(
            prompt = prompt("tone", params) { system(mode.systemPrompt) },
            model = model,
            maxAgentIterations = MAX_AGENT_ITERATIONS,
        )
    val (strategy, toolRegistry) =
        when (mode) {
            ToneMode.TOOL_CALLING -> {
                toneStrategy to toneToolRegistry
            }

            // The leaf tools are in the registry for the environment to run; the strategy shows the LLM only run_code.
            ToneMode.CODE_MODE -> {
                toneCodeModeTool().let { codeMode ->
                    toneCodeModeStrategy(codeMode) to
                        ToolRegistry {
                            tools(ToneTools())
                            tool(codeMode)
                        }
                }
            }
        }
    return AIAgent(
        promptExecutor = promptExecutor,
        agentConfig = agentConfig,
        strategy = strategy,
        toolRegistry = toolRegistry,
        installFeatures = installFeatures,
    )
}
