package dev.alessandrojcm.customsubgraph

import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.ext.agent.subgraphWithTask
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeToolSelection
import dev.alessandrojcm.codemode.decodeValueOrNull
import dev.alessandrojcm.codemode.programResults
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the research subgraph hands the plan subgraph: every search its program ran, as the program returned them. */
@Serializable
data class Research(
    val findings: List<SearchResult>,
)

/** What the plan subgraph hands the write subgraph. */
@Serializable
data class Outline(
    @property:LLMDescription("The article's title.")
    val title: String,
    @property:LLMDescription("The article's 3 to 5 key points, in order.")
    val keyPoints: List<String>,
)

/** The research subgraph's task: one program for [CodeModeTool.DEFAULT_NAME] that runs several searches at once. */
fun researchTask(topic: String): String =
    "You are a research assistant. Research the following topic: $topic\n" +
        "Write one program for the ${CodeModeTool.DEFAULT_NAME} tool. " +
        "It runs several web searches on different aspects of the topic at once with Promise.all, " +
        "and may run follow-up searches based on what they find. " +
        "The program's value must be the array of search results, exactly as ${WebSearchTools.WEB_SEARCH} " +
        "returned them."

/** What the research subgraph tells the LLM when it answers in text instead of calling [CodeModeTool.DEFAULT_NAME]. */
const val RESEARCH_REMINDER: String =
    "Do the research by calling ${CodeModeTool.DEFAULT_NAME}. Its program's value must be the array of search results."

/** The plan subgraph's task, as Koog's example words it, with the research spelled out. */
fun planTask(research: Research): String =
    "You are an expert writer. Based on the following research, create a structured outline with 3-5 key points " +
        "for a short article:\n" +
        research.findings.joinToString("\n") { result ->
            "Search '${result.query}':\n" + result.snippets.joinToString("\n") { "- $it" }
        }

/** The write subgraph's task, as Koog's example words it. */
fun writeTask(outline: Outline): String =
    "You are a skilled writer. Using the following outline, write a concise and informative summary " +
        "(2-3 paragraphs):\n# ${outline.title}\n" +
        outline.keyPoints.joinToString("\n") { "- $it" }

private val programValueJson = Json { ignoreUnknownKeys = true }

/**
 * The value of the program the code-mode tool ran, decoded as search results, or `null` if no program ran, or it
 * failed, or its value isn't an array of search results.
 */
internal fun ReceivedToolResults.programFindings(): List<SearchResult>? =
    programResults().singleOrNull()?.decodeValueOrNull<List<SearchResult>>(programValueJson)

/**
 * Koog's CustomSubgraph example: research a topic, plan an outline from the research, and write a summary from the
 * outline, each in a subgraph of its own.
 *
 * The research subgraph is in code mode: its LLM sees only [codeMode], and writes one program that runs its searches
 * in parallel. The program's value is the subgraph's output, decoded as [Research], so the search results reach the
 * plan subgraph as the tool returned them rather than restated by the LLM, and with one LLM call fewer. A program that
 * fails or returns something else goes back to the LLM to fix.
 *
 * Plan and write are Koog's [subgraphWithTask] with no tools: their LLM sees only the finish tool, which returns the
 * structured [Outline] and the summary.
 */
fun researchAssistantStrategy(codeMode: CodeModeTool): AIAgentGraphStrategy<String, String> =
    strategy("research-assistant") {
        val research by subgraph<String, Research>("research", codeModeToolSelection(codeMode)) {
            val requestProgram by nodeLLMRequest()
            val runProgram by nodeExecuteTools(parallel = true)
            val sendProgramOutcome by nodeLLMSendToolResults()
            // Ends the subgraph with the program's value. The run_code result still goes into the history, as Koog's
            // finalizeTask does for its finish tool, so the next LLM call sees no tool call without a result.
            val acceptFindings by node<ReceivedToolResults, Research> { results ->
                llm.writeSession {
                    appendPrompt { user { results.toolResults.forEach { toolResult(it.toMessagePart()) } } }
                }
                Research(checkNotNull(results.programFindings()))
            }

            edge(nodeStart forwardTo requestProgram transformed { topic -> researchTask(topic) })
            edge(requestProgram forwardTo runProgram onToolCalls { true })
            edge(requestProgram forwardTo requestProgram onTextMessage { true } transformed { RESEARCH_REMINDER })
            edge(runProgram forwardTo acceptFindings onCondition { it.programFindings() != null })
            edge(runProgram forwardTo sendProgramOutcome)
            edge(sendProgramOutcome forwardTo runProgram onToolCalls { true })
            edge(sendProgramOutcome forwardTo requestProgram onTextMessage { true } transformed { RESEARCH_REMINDER })
            edge(acceptFindings forwardTo nodeFinish)
        }

        val plan by subgraphWithTask<Research, Outline>(tools = emptyList(), name = "plan") { research ->
            planTask(research)
        }

        val write by subgraphWithTask<Outline, String>(tools = emptyList(), name = "write") { outline ->
            writeTask(outline)
        }

        nodeStart then research then plan then write then nodeFinish
    }
