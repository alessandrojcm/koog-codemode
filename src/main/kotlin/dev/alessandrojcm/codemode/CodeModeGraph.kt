package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.entity.ToolSelectionStrategy
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.environment.AIAgentEnvironment
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Executes the LLM's tool calls, as `nodeExecuteTools(parallel = true)` does, with code mode able to run: a
 * [CodeModeTool] call runs its program here, and the program's own calls go through this node's environment.
 *
 * Koog's features therefore see the [CodeModeTool.NAME] call and, as further tool calls in the same node, every call
 * its program makes. Put the leaf tools in the agent's registry, and show the LLM only [CodeModeTool.NAME] with
 * [codeModeToolSelection].
 */
public fun nodeExecuteToolsInCodeMode(name: String? = null): AIAgentNodeDelegate<ToolCalls, ReceivedToolResults> =
    node(name) { calls ->
        // Koog runs a tool in the coroutine that asks for it, so the tool finds the environment in its context.
        withContext(CodeModeEnvironment(environment)) {
            ReceivedToolResults(environment.executeTools(calls.toolCalls))
        }
    }

/** For a subgraph in code mode: the LLM sees [codeMode] alone, while the leaf tools stay in the registry. */
public fun codeModeToolSelection(codeMode: CodeModeTool): ToolSelectionStrategy =
    ToolSelectionStrategy.Tools(listOf(codeMode.descriptor))

/** The environment [nodeExecuteToolsInCodeMode] gives the [CodeModeTool] it runs. */
internal class CodeModeEnvironment(
    val environment: AIAgentEnvironment,
) : AbstractCoroutineContextElement(CodeModeEnvironment) {
    companion object Key : CoroutineContext.Key<CodeModeEnvironment>
}
