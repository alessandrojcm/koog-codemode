package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.agent.entity.ToolSelectionStrategy
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphDelegate
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolDescriptor

/**
 * For a subgraph in code mode: the LLM sees [codeMode], and [alsoVisible], such as a finish tool the LLM calls
 * directly, while the leaf tools stay in the registry for programs to call.
 */
public fun codeModeToolSelection(
    codeMode: CodeModeTool,
    vararg alsoVisible: ToolDescriptor,
): ToolSelectionStrategy = ToolSelectionStrategy.Tools(listOf(codeMode.descriptor) + alsoVisible)

/**
 * A subgraph that does its input as a task in code mode: the LLM, seeing only [codeMode], writes programs for it until
 * it answers in text, which is the subgraph's output.
 *
 * Its loop is the standard one: ask the LLM; run the tool calls it makes, in parallel, with Koog's `nodeExecuteTools`;
 * send it their results; until it answers in text. A response with both text and tool calls runs the calls. Its nodes
 * are named after [name], so that a strategy can hold several such subgraphs.
 *
 * Koog's own subgraphs run code-mode calls too: for a task that ends with a typed result, use Koog's
 * `subgraphWithTask(tools = listOf(codeMode))`, whose finish tool the LLM calls directly.
 */
public fun subgraphWithCodeMode(
    codeMode: CodeModeTool,
    name: String? = null,
): AIAgentSubgraphDelegate<String, String> =
    subgraph(name, toolSelectionStrategy = codeModeToolSelection(codeMode)) {
        val prefix = name?.let { "$it-" }.orEmpty()
        val callLLM by nodeLLMRequest("${prefix}request")
        val executeTools by nodeExecuteTools("${prefix}execute-tools", parallel = true)
        val sendToolResults by nodeLLMSendToolResults("${prefix}send-tool-results")
        edge(nodeStart forwardTo callLLM)
        // Tool-call edges come first: edges are tried in order, and a response with text and tool calls must run them.
        edge(callLLM forwardTo executeTools onToolCalls { true })
        edge(callLLM forwardTo nodeFinish onTextMessage { true })
        edge(executeTools forwardTo sendToolResults)
        edge(sendToolResults forwardTo executeTools onToolCalls { true })
        edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
    }

/**
 * A strategy that does its input in code mode, in one [subgraphWithCodeMode] of [codeMode], and answers with the LLM's
 * last text. With [CodeModeTool.toolRegistry] as the registry, it is a whole code-mode agent:
 *
 * ```kotlin
 * val codeMode = CodeModeTool(MyTools().asTools())
 * val agent = AIAgent(executor, agentConfig, codeModeStrategy(codeMode), codeMode.toolRegistry)
 * ```
 */
public fun codeModeStrategy(
    codeMode: CodeModeTool,
    name: String = "code-mode",
): AIAgentGraphStrategy<String, String> =
    strategy(name) {
        val solve by subgraphWithCodeMode(codeMode, "solve")
        nodeStart then solve then nodeFinish
    }
