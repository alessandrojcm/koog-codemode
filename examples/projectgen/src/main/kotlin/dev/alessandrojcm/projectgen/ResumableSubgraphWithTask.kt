package dev.alessandrojcm.projectgen

import ai.koog.agents.core.agent.context.AIAgentGraphContextBase
import ai.koog.agents.core.agent.entity.ToolSelectionStrategy
import ai.koog.agents.core.dsl.builder.AIAgentSubgraphDelegate
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ToolCalls
import ai.koog.agents.core.dsl.extension.nodeDoNothing
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.ext.agent.SubgraphWithTaskUtils
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.kotlinx.toKoogJSONObject

/**
 * Koog's `subgraphWithTask` with [tools] as its tools, in a form an agent can resume from a checkpoint taken inside it:
 * the LLM does the task with [tools], then calls Koog's finish tool (`finalize_task_result`) with the subgraph's
 * [Output]. In code mode [tools] is a single code-mode tool, and the LLM does the task in programs for it; in
 * tool-calling mode it is the leaf tools themselves, as in Koog's example.
 *
 * Koog's own `subgraphWithTask(tools = listOf(codeMode))` runs code mode too, durably with `DurableCodeMode`, and the
 * subgraphs of an agent that never recovers could use it. But it keeps the tools to restore in the agent's storage
 * when it starts, and an agent that `Persistence` resumed inside it fails in its finalize node (a
 * `NullPointerException` in Koog 1.4.0). This loop keeps no such state:
 *
 * - The LLM sees [tools] and the finish tool, and must call one of them (tool choice "required", as Koog does).
 * - A response with a finish call goes to [finishWith], which decodes it, answers every call in the response, and ends
 *   the subgraph; with arguments it can't decode, it asks the LLM again instead.
 * - Any other response with tool calls runs in Koog's `nodeExecuteTools`, and its results go back to the LLM.
 * - A text response fails the subgraph, as Koog's does for a model that supports tool choice.
 *
 * The finish tool is not one of a code-mode tool's tools, so a program can't call it: a subgraph ends only when the
 * LLM calls it directly. Node names are prefixed with [name], so the subgraphs of one strategy keep distinct node
 * names.
 */
internal inline fun <reified Input, reified Output> resumableSubgraphWithTask(
    name: String,
    tools: List<ToolDescriptor>,
    noinline defineTask: suspend AIAgentGraphContextBase.(input: Input) -> String,
): AIAgentSubgraphDelegate<Input, Output> {
    val finishTool = SubgraphWithTaskUtils.finishTool<Output>()
    return subgraph(name, toolSelectionStrategy = ToolSelectionStrategy.Tools(tools + finishTool.descriptor)) {
        val setupTask by node<Input, String>("$name-setup") { input ->
            llm.writeSession { setToolChoiceRequired() }
            defineTask(input)
        }
        val callLLM by nodeLLMRequest("$name-request")
        val decide by nodeDoNothing<Message.Assistant>("$name-decide")
        val runTools by nodeExecuteTools("$name-run-tools", parallel = true)
        val sendResults by nodeLLMSendToolResults("$name-send-results")
        val finish by node<ToolCalls, Output?>("$name-finish") { calls -> finishWith(finishTool, calls.toolCalls) }
        val askAgain by node<Output?, Message.Assistant>("$name-ask-again") { llm.writeSession { requestLLM() } }

        nodeStart then setupTask then callLLM then decide
        edge(
            decide forwardTo finish
                onCondition { response -> response.toolCalls().any { it.tool == finishTool.name } }
                transformed { response -> ToolCalls(response.toolCalls()) },
        )
        edge(decide forwardTo runTools onToolCalls { true })
        edge(
            decide forwardTo nodeFinish onTextMessage { true } transformed { text ->
                error("Subgraph $name must end by calling ${finishTool.name}, but the LLM answered in text: $text")
            },
        )
        runTools then sendResults then decide
        edge(finish forwardTo nodeFinish onCondition { it != null } transformed { checkNotNull(it) })
        edge(finish forwardTo askAgain onCondition { it == null })
        askAgain then decide
    }
}

/** The tool calls in this response. */
internal fun Message.Assistant.toolCalls(): List<MessagePart.Tool.Call> =
    parts.filterIsInstance<MessagePart.Tool.Call>()

/**
 * Decodes the finish call among [calls] and answers every call in the prompt, as a tool result must follow each tool
 * call: the finish call with its arguments, the others as not run. Returns the decoded output, or `null`, with the
 * decoding error as the finish call's result, if its arguments don't decode.
 */
internal suspend fun <Output> AIAgentGraphContextBase.finishWith(
    finishTool: Tool<Output, Output>,
    calls: List<MessagePart.Tool.Call>,
): Output? {
    val finishCall = calls.first { it.tool == finishTool.name }
    val decoded =
        try {
            Result.success(finishTool.decodeArgs(finishCall.argsJson.toKoogJSONObject(), config.serializer))
        } catch (invalid: IllegalArgumentException) {
            Result.failure(invalid)
        }
    llm.writeSession {
        appendPrompt {
            user {
                calls.forEach { call ->
                    when {
                        call !== finishCall -> {
                            toolResult(
                                call.id,
                                call.tool,
                                "Not run: ${finishTool.name} ended the task.",
                                isError = true,
                            )
                        }

                        decoded.isSuccess -> {
                            toolResult(call.id, call.tool, call.args)
                        }

                        else -> {
                            val reason = decoded.exceptionOrNull()?.message.orEmpty()
                            toolResult(call.id, call.tool, "Invalid arguments: $reason. Call it again.", isError = true)
                        }
                    }
                }
            }
        }
    }
    return decoded.getOrNull()
}
