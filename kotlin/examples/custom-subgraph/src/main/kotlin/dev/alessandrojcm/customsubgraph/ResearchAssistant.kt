package dev.alessandrojcm.customsubgraph

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.examples.support.GoModel

/** As in Koog's example: enough for the three subgraphs, with room for the research program to be fixed. */
private const val MAX_AGENT_ITERATIONS = 50

/** Shared by every subgraph, so it says nothing of tools: each subgraph's task does. */
private const val SYSTEM_PROMPT = "You help research a topic and write a short article about it."

/** How the research subgraph runs its searches. Plan and write are the same in both. */
enum class ResearchMode {
    /**
     * As Koog's example does: the LLM calls `web_search` itself, a round trip per batch of searches, and finishes with
     * the findings it restates as [Research].
     */
    TOOL_CALLING,

    /**
     * The LLM writes one program for [CodeModeTool] that runs the searches at once; the program's value is the
     * [Research], so the LLM never restates the results.
     */
    CODE_MODE,
}

/**
 * The research assistant on [llm]'s model and parameters: [researchAssistantStrategy] over [webSearch], with its
 * research subgraph in [mode].
 *
 * In [ResearchMode.CODE_MODE] the registry holds [webSearch], which the environment runs when a research program calls
 * it, and the code-mode tool; the research subgraph shows the LLM only the code-mode tool. In
 * [ResearchMode.TOOL_CALLING] it holds [webSearch] alone, which the research subgraph shows the LLM. Plan and write
 * show it neither.
 */
fun researchAssistant(
    promptExecutor: PromptExecutor,
    llm: GoModel,
    mode: ResearchMode = ResearchMode.CODE_MODE,
    webSearch: WebSearchTools = WebSearchTools(),
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val (strategy, toolRegistry) =
        when (mode) {
            ResearchMode.TOOL_CALLING -> {
                toolCallingResearchAssistantStrategy(webSearch) to ToolRegistry { tools(webSearch) }
            }

            ResearchMode.CODE_MODE -> {
                val codeMode = researchCodeModeTool(webSearch)
                researchAssistantStrategy(codeMode) to codeMode.toolRegistry
            }
        }
    return AIAgent(
        promptExecutor = promptExecutor,
        agentConfig =
            AIAgentConfig(
                prompt = prompt("research-assistant", llm.params) { system(SYSTEM_PROMPT) },
                model = llm.model,
                maxAgentIterations = MAX_AGENT_ITERATIONS,
            ),
        strategy = strategy,
        toolRegistry = toolRegistry,
        installFeatures = installFeatures,
    )
}

/** Code mode over [webSearch]: programs call it as `tools.web_search({ query })`. */
fun researchCodeModeTool(webSearch: WebSearchTools): CodeModeTool = CodeModeTool(webSearch.asTools())
