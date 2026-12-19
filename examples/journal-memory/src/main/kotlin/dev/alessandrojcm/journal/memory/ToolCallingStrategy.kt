package dev.alessandrojcm.journal.memory

import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls

/**
 * Plain Koog tool calling, [BillingMode.TOOL_CALLING]'s graph: call the LLM, run the tools it asks for one after
 * another, send back their results, until it answers in text.
 *
 * Tool-call edges are declared before text edges: edges are tried in order, and a reply carrying both text and tool
 * calls must keep the loop going rather than finish early.
 */
fun toolCallingStrategy(): AIAgentGraphStrategy<String, String> =
    strategy("billing-tool-calling") {
        val callLLM by nodeLLMRequest()
        val executeTools by nodeExecuteTools(parallel = false)
        val sendToolResults by nodeLLMSendToolResults()

        edge(nodeStart forwardTo callLLM)
        edge(callLLM forwardTo executeTools onToolCalls { true })
        edge(callLLM forwardTo nodeFinish onTextMessage { true })
        edge(executeTools forwardTo sendToolResults)
        edge(sendToolResults forwardTo executeTools onToolCalls { true })
        edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
    }
