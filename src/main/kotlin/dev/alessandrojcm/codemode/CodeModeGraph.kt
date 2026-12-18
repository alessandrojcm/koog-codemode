package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.context.feature
import ai.koog.agents.core.agent.entity.ToolSelectionStrategy
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.serialization.kotlinx.toKoogJSONElement
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Executes the LLM's tool calls, as `nodeExecuteTools(parallel = true)` does, with code mode able to run: a
 * [CodeModeTool] call runs its program here, and the program's own calls go through this node's environment.
 *
 * Koog's features therefore see the [CodeModeTool.NAME] call and, as further tool calls in the same node, every call
 * its program makes. A [CodeModeTool.NAME] call whose program failed is a failed tool call: Koog's features see
 * `onToolCallFailed` with a [ProgramFailureException], and its result, which the LLM reads with `isError = true`, has
 * the program's [ProgramResult.Failure] as its `result` and its [rendered text][ProgramResult.render] as its `output`.
 * Read a call's [ProgramResult] with [programResult].
 *
 * Put the leaf tools in the agent's registry, and show the LLM only [CodeModeTool.NAME] with [codeModeToolSelection].
 *
 * With [DurableCodeMode] installed, each [CodeModeTool.NAME] call is a durable program run, and a failure that makes it
 * unsafe to continue fails this node, and the agent run, instead of reaching the LLM; see [DurableCodeMode].
 */
public fun nodeExecuteToolsInCodeMode(name: String? = null): AIAgentNodeDelegate<ToolCalls, ReceivedToolResults> =
    node(name) { calls ->
        val durable = feature(DurableCodeMode)
        // Koog runs a tool in the coroutine that asks for it, so the tool finds the environment in its context.
        withContext(CodeModeEnvironment(environment)) {
            val results =
                durable?.executeTools(environment, runId, calls.toolCalls)
                    ?: environment.executeTools(calls.toolCalls)
            ReceivedToolResults(results.map { it.withProgramFailure() })
        }
    }

/**
 * For a [CodeModeTool.NAME] call whose program failed, the result Koog made of its [ProgramFailureException], with the
 * program's own text for the LLM instead of Koog's wrapping of the exception's message, and its
 * [ProgramResult.Failure] as the result. Any other result is returned as is.
 */
private fun ReceivedToolResult.withProgramFailure(): ReceivedToolResult {
    val failure = ((resultKind as? ToolResultKind.Failure)?.error as? ProgramFailureException)?.result ?: return this
    return copy(output = failure.render(), result = failure.toJson().toKoogJSONElement())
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
