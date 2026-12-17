package dev.alessandrojcm.customsubgraph

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.CodeModeTool

/** As in Koog's example: enough for the three subgraphs, with room for the research program to be fixed. */
private const val MAX_AGENT_ITERATIONS = 50

/** Shared by every subgraph, so it says nothing of tools: each subgraph's task does. */
private const val SYSTEM_PROMPT = "You help research a topic and write a short article about it."

/**
 * The research assistant: [researchAssistantStrategy] over [webSearch].
 *
 * The registry holds [webSearch], which the environment runs when a research program calls it, and the code-mode
 * tool; the research subgraph shows the LLM only the code-mode tool, and plan and write show it neither.
 */
fun researchAssistant(
    promptExecutor: PromptExecutor,
    model: LLModel,
    params: LLMParams = LLMParams(temperature = 0.0),
    webSearch: WebSearchTools = WebSearchTools(),
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val codeMode = researchCodeModeTool(webSearch)
    return AIAgent(
        promptExecutor = promptExecutor,
        agentConfig =
            AIAgentConfig(
                prompt = prompt("research-assistant", params) { system(SYSTEM_PROMPT) },
                model = model,
                maxAgentIterations = MAX_AGENT_ITERATIONS,
            ),
        strategy = researchAssistantStrategy(codeMode),
        toolRegistry =
            ToolRegistry {
                tools(webSearch)
                tool(codeMode)
            },
        installFeatures = installFeatures,
    )
}

/** Code mode over [webSearch]: programs call it as `tools.web_search({ query })`. */
fun researchCodeModeTool(webSearch: WebSearchTools): CodeModeTool =
    CodeModeTool(webSearch.asTools().map { it.descriptor })
