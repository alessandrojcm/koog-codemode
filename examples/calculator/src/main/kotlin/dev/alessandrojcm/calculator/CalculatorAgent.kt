package dev.alessandrojcm.calculator

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.ext.tool.AskUser
import ai.koog.agents.ext.tool.SayToUser
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import dev.alessandrojcm.codemode.CodeModeTool

/**
 * Enough for a long calculation without code mode: each round of tool calls takes two or three node runs, and a
 * calculation with a long chain of dependent steps needs a round per step.
 */
private const val MAX_AGENT_ITERATIONS = 200

/** How the agent does arithmetic. */
enum class CalculatorMode(
    val systemPrompt: String,
) {
    /** The LLM calls the arithmetic tools itself, as the notebook does. */
    TOOL_CALLING("You are a calculator. Always use the provided tools for arithmetic."),

    /** The LLM writes one program for [CodeModeTool], which calls the arithmetic tools. */
    CODE_MODE(
        "You are a calculator. Do all arithmetic by writing a single program for the ${CodeModeTool.NAME} tool, " +
            "doing every arithmetic operation with the tools rather than JavaScript operators, " +
            "then answer with its result.",
    ),
}

/** Calculator tools plus the built-ins for asking the user for clarification and talking to them. */
val calculatorToolRegistry: ToolRegistry =
    ToolRegistry {
        tool(AskUser)
        tool(SayToUser)
        tools(CalculatorTools())
    }

/** Code mode over the calculator tools: programs call them as `tools.plus({ a, b })` and so on. */
fun calculatorCodeModeTool(): CodeModeTool = CodeModeTool(CalculatorTools().asTools().map { it.descriptor })

/** Keep the temperature in [params] low so the arithmetic plan is deterministic. */
fun calculatorAgent(
    promptExecutor: PromptExecutor,
    model: LLModel,
    params: LLMParams = LLMParams(temperature = 0.0),
    mode: CalculatorMode = CalculatorMode.TOOL_CALLING,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, String> {
    val agentConfig =
        AIAgentConfig(
            prompt = prompt("calculator", params) { system(mode.systemPrompt) },
            model = model,
            maxAgentIterations = MAX_AGENT_ITERATIONS,
        )
    val (strategy, toolRegistry) =
        when (mode) {
            CalculatorMode.TOOL_CALLING -> {
                calculatorStrategy to calculatorToolRegistry
            }

            // The leaf tools are in the registry for the environment to run; the strategy shows the LLM only run_code.
            CalculatorMode.CODE_MODE -> {
                calculatorCodeModeTool().let { codeMode ->
                    calculatorCodeModeStrategy(codeMode) to
                        ToolRegistry {
                            tools(CalculatorTools())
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
