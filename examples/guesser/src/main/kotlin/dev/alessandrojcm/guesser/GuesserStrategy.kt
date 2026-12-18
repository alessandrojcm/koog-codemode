package dev.alessandrojcm.guesser

import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphBuilderBase
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeToolSelection
import dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode

/**
 * The guessing agent's loop in code mode: a subgraph whose LLM sees only [codeMode], so it writes one program that
 * asks all its questions, while the question tools stay in the agent's registry for the environment to run.
 */
fun guesserCodeModeStrategy(codeMode: CodeModeTool): AIAgentGraphStrategy<String, String> =
    strategy("guesser-code-mode") {
        val solve by subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
            toolLoop(nodeExecuteToolsInCodeMode())
        }
        edge(nodeStart forwardTo solve)
        edge(solve forwardTo nodeFinish)
    }

/**
 * Call the LLM, run the program it writes, send back its result, until it answers in text.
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

    edge(nodeStart forwardTo callLLM)

    edge(callLLM forwardTo executeTools onToolCalls { true })
    edge(callLLM forwardTo nodeFinish onTextMessage { true })

    edge(executeTools forwardTo sendToolResults)
    edge(sendToolResults forwardTo executeTools onToolCalls { true })
    edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
}
