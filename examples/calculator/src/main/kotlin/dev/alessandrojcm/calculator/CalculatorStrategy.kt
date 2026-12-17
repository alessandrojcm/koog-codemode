package dev.alessandrojcm.calculator

import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphBuilderBase
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMCompressHistory
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeToolSelection
import dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode

/** Token count above which accumulated tool results are summarised before talking to the LLM again. */
internal const val MAX_TOKENS_THRESHOLD = 1000

/**
 * Lets the LLM request several tool calls in one turn, runs them in parallel and feeds the results back,
 * compressing the history first once token usage passes [MAX_TOKENS_THRESHOLD].
 */
val calculatorStrategy: AIAgentGraphStrategy<String, String> =
    strategy("calculator") {
        toolLoop(nodeExecuteTools(parallel = true))
    }

/**
 * [calculatorStrategy]'s loop in code mode: inside a subgraph whose LLM sees only [codeMode], whose programs call the
 * leaf tools through the agent's environment.
 */
fun calculatorCodeModeStrategy(codeMode: CodeModeTool): AIAgentGraphStrategy<String, String> =
    strategy("calculator-code-mode") {
        val solve by subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
            toolLoop(nodeExecuteToolsInCodeMode())
        }
        edge(nodeStart forwardTo solve)
        edge(solve forwardTo nodeFinish)
    }

/**
 * Call the LLM, run the tools it asks for, send back their results, until it answers in text.
 *
 * Tool-call edges are declared before text edges: edges are tried in order, and a reply carrying both
 * text and tool calls must keep the loop going rather than finish early.
 */
private fun AIAgentSubgraphBuilderBase<String, String>.toolLoop(
    executeToolsNode: AIAgentNodeDelegate<ToolCalls, ReceivedToolResults>,
) {
    val callLLM by nodeLLMRequest()
    val executeTools by executeToolsNode
    val sendToolResults by nodeLLMSendToolResults()
    val compressHistory by nodeLLMCompressHistory<ReceivedToolResults>()

    edge(nodeStart forwardTo callLLM)

    edge(callLLM forwardTo executeTools onToolCalls { true })
    edge(callLLM forwardTo nodeFinish onTextMessage { true })

    edge(
        executeTools forwardTo compressHistory
            onCondition { llm.readSession { prompt.latestTokenUsage > MAX_TOKENS_THRESHOLD } },
    )
    edge(compressHistory forwardTo sendToolResults)
    edge(
        executeTools forwardTo sendToolResults
            onCondition { llm.readSession { prompt.latestTokenUsage <= MAX_TOKENS_THRESHOLD } },
    )

    edge(sendToolResults forwardTo executeTools onToolCalls { true })
    edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
}
