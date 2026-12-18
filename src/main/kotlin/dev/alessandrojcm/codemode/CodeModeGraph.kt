package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.context.AIAgentGraphContextBase
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.agent.entity.ToolSelectionStrategy
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphBuilderBase
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphDelegate
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.serialization.TypeToken
import ai.koog.serialization.typeToken
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.serializer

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
 * For a task whose result is a program's value, use the other [subgraphWithCodeMode], which takes a typed input and
 * output. Koog's own subgraphs run code-mode calls too: Koog's `subgraphWithTask(tools = listOf(codeMode))` ends with
 * a finish tool the LLM calls directly.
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
 * A subgraph whose output is a program's value: [defineTask] turns its input into a task, the LLM, seeing only
 * [codeMode], writes programs for it, and the first program whose value decodes as [Output] ends the subgraph with
 * that value. The data reaches the next node as the program returned it, not restated by the LLM, and with one LLM
 * call fewer.
 *
 * The task should say what the program must return. A program that fails, or whose value doesn't decode as [Output],
 * goes back to the LLM to fix, as any tool result does. An LLM that answers in text instead is reminded to call
 * [codeMode], and told the type its program must return. The value is decoded with unknown keys ignored.
 *
 * Its loop is the other [subgraphWithCodeMode]'s, and its nodes are named after [name] in the same way:
 *
 * ```kotlin
 * val research by subgraphWithCodeMode<String, Research>(codeMode, "research") { topic ->
 *     "Research $topic. Write one program for run_code whose value is { findings: [...] }, the search results."
 * }
 * ```
 */
public inline fun <reified Input, reified Output : Any> subgraphWithCodeMode(
    codeMode: CodeModeTool,
    name: String? = null,
    noinline defineTask: suspend AIAgentGraphContextBase.(input: Input) -> String,
): AIAgentSubgraphDelegate<Input, Output> =
    subgraph(name, toolSelectionStrategy = codeModeToolSelection(codeMode)) {
        setupSubgraphWithCodeMode(codeMode, name, typeToken<Output>(), serializer<Output>(), defineTask)
    }

/** The typed [subgraphWithCodeMode]'s nodes and edges, out of line so that the inline function stays small. */
@PublishedApi
internal fun <Input, Output : Any> AIAgentSubgraphBuilderBase<Input, Output>.setupSubgraphWithCodeMode(
    codeMode: CodeModeTool,
    name: String?,
    outputType: TypeToken,
    deserializer: DeserializationStrategy<Output>,
    defineTask: suspend AIAgentGraphContextBase.(input: Input) -> String,
) {
    val prefix = name?.let { "$it-" }.orEmpty()
    val type =
        outputType
            .typeScript()
            .takeIf { it != UNKNOWN_TYPE }
            ?.let { ", of type `$it`" }
            .orEmpty()
    val reminder =
        "Do the task by calling ${codeMode.descriptor.name}, not in text: " +
            "the value its program returns is the task's result$type."

    fun ReceivedToolResults.value(): Output? =
        programResults().firstNotNullOfOrNull { it.decodeValueOrNull(deserializer, programResultJson) }

    val requestProgram by nodeLLMRequest("${prefix}request")
    val runPrograms by nodeExecuteTools("${prefix}execute-tools", parallel = true)
    val sendResults by nodeLLMSendToolResults("${prefix}send-tool-results")
    // Puts the tool results into the history before the subgraph ends, as Koog's subgraphWithTask does for its finish
    // tool, so that the next LLM call sees no tool call without a result.
    val acceptValue by node<ReceivedToolResults, ReceivedToolResults>("${prefix}accept-value") { results ->
        llm.writeSession {
            appendPrompt { user { results.toolResults.forEach { toolResult(it.toMessagePart()) } } }
        }
        results
    }

    edge(nodeStart forwardTo requestProgram transformed defineTask)
    edge(requestProgram forwardTo runPrograms onToolCalls { true })
    edge(requestProgram forwardTo requestProgram onTextMessage { true } transformed { reminder })
    edge(runPrograms forwardTo acceptValue onCondition { it.value() != null })
    edge(runPrograms forwardTo sendResults)
    edge(sendResults forwardTo runPrograms onToolCalls { true })
    edge(sendResults forwardTo requestProgram onTextMessage { true } transformed { reminder })
    edge(acceptValue forwardTo nodeFinish transformed { checkNotNull(it.value()) })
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
