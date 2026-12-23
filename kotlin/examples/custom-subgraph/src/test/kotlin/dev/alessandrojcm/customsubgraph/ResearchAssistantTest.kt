package dev.alessandrojcm.customsubgraph

import ai.koog.agents.core.tools.reflect.ToolFromCallable
import ai.koog.agents.ext.agent.SubgraphWithTaskUtils
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.MockExecutorDSLBuilder
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import dev.alessandrojcm.examples.support.GoModel
import dev.alessandrojcm.examples.support.Price
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.reflect.KParameter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val TOPIC = "the history of artificial intelligence"
private const val SESSION = "research-1"
private const val CALL_ID = "call-research"
private const val FOLLOW_UP = "Dartmouth workshop"
private const val SUMMARY =
    "AI began at the 1956 Dartmouth workshop, lived through two winters, and boomed with deep learning."

private val FIRST_QUERIES = listOf("history of AI", "AI winter", "deep learning")

private val FIRST_QUERIES_JS = FIRST_QUERIES.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }

/** Three searches at once, then a follow-up search once they are in, returning all four results as `Research`. */
private val PROGRAM =
    """
    const first = await Promise.all(
      $FIRST_QUERIES_JS.map((query) => tools.web_search({ query })),
    )
    const followUp = await tools.web_search({ query: "$FOLLOW_UP" })
    return { findings: [...first, followUp] }
    """.trimIndent()

private val OUTLINE = Outline("Booms and winters", listOf("Dartmouth", "Two winters", "Deep learning"))

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools, LLMCapability.ToolChoice),
        contextLength = 100_000,
    )

/** Kills the agent run, as a node dying would: Koog's environment turns a tool's `Exception` into a result. */
private class NodeCrash : Error("simulated node crash")

/** What the searches find, in [PROGRAM]'s order. */
private suspend fun expectedResearch(): Research {
    val search = WebSearchTools()
    return Research((FIRST_QUERIES + FOLLOW_UP).map { search.webSearch(it) })
}

/**
 * An LLM that writes [program] for the research task, as a call with id [CALL_ID], then calls the finish tools of plan
 * and write. [extra] adds responses ahead of the default.
 */
private fun executor(
    program: String = PROGRAM,
    extra: MockExecutorDSLBuilder.() -> Unit = {},
) = getMockExecutor {
    // Durable mode needs the call's id, which the mock keeps only on exact matches.
    mockLLMProgram(program, CALL_ID) onRequestEquals researchTask(TOPIC)
    mockLLMToolCall(SubgraphWithTaskUtils.finishTool<Outline>(), OUTLINE) onRequestContains "structured outline"
    mockLLMToolCall(SubgraphWithTaskUtils.finishTool<String>(), SUMMARY) onRequestContains "informative summary"
    extra()
    mockLLMAnswer("unexpected request").asDefaultResponse
}

/**
 * An LLM that, in tool calling, calls `web_search` for each of [FIRST_QUERIES] in one response, then finishes research
 * with their results restated as [Research], then calls the finish tools of plan and write.
 */
private suspend fun toolCallingExecutor(): PromptExecutor {
    val research = firstResearch()
    return getMockExecutor {
        val search = WebSearchTools().asTools().single { it.name == WebSearchTools.WEB_SEARCH }
        val query = search.callable.parameters.single { it.kind == KParameter.Kind.VALUE }
        mockLLMToolCall(
            FIRST_QUERIES.map { search to ToolFromCallable.Args(mapOf(query to it)) },
        ) onRequestEquals toolCallingResearchTask(TOPIC)
        // The search results come back as JSON; plan's task spells them out without it.
        mockLLMToolCall(SubgraphWithTaskUtils.finishTool<Research>(), research) onRequestContains "\"snippets\""
        mockLLMToolCall(SubgraphWithTaskUtils.finishTool<Outline>(), OUTLINE) onRequestContains "structured outline"
        mockLLMToolCall(SubgraphWithTaskUtils.finishTool<String>(), SUMMARY) onRequestContains "informative summary"
        mockLLMAnswer("unexpected request").asDefaultResponse
    }
}

/** What the searches of [FIRST_QUERIES] find, in order. */
private suspend fun firstResearch(): Research {
    val search = WebSearchTools()
    return Research(FIRST_QUERIES.map { search.webSearch(it) })
}

/** The mock [model] as the agent's model, free, at temperature 0 as the live runs ask for. */
private val mockLLM = GoModel(model, LLMParams(temperature = 0.0), Price(0.0, 0.0))

/** One LLM call: the tools it offered and the last message it sent. */
private data class LLMCall(
    val tools: List<String>,
    val lastMessage: Message,
)

class ResearchAssistantTest {
    private val llmCalls = ConcurrentLinkedQueue<LLMCall>()
    private val subgraphOutputs = ConcurrentLinkedQueue<Pair<String, Any?>>()
    private val searches = ConcurrentLinkedQueue<String>()

    private fun recordingSearch(onSearch: suspend (String) -> Unit = {}) =
        WebSearchTools {
            searches += it
            onSearch(it)
        }

    @Test
    fun `each subgraph offers its own tools, and the research program's value reaches plan as Research`() =
        runTest(timeout = 30.seconds) {
            val summary =
                researchAssistant(executor(), mockLLM, webSearch = recordingSearch()) {
                    handleEvents {
                        onLLMCallStarting {
                            llmCalls += LLMCall(it.tools.map { t -> t.name }, it.prompt.messages.last())
                        }
                        onSubgraphExecutionCompleted { subgraphOutputs += it.subgraph.name to it.output }
                    }
                }.use { it.run(TOPIC) }

            assertEquals(SUMMARY, summary)
            val finish = SubgraphWithTaskUtils.finishTool<Outline>().name
            assertEquals(
                listOf(listOf(CodeModeTool.DEFAULT_NAME), listOf(finish), listOf(finish)),
                llmCalls.map { it.tools },
            )
            // The program ran three searches at once, then the follow-up.
            assertEquals(FIRST_QUERIES.sorted(), searches.take(3).sorted())
            assertEquals(FOLLOW_UP, searches.last())
            // No LLM call between the program and plan: research's output is the program's value, decoded.
            val research = expectedResearch()
            assertEquals(
                listOf("research" to research, "plan" to OUTLINE, "write" to SUMMARY),
                subgraphOutputs.toList(),
            )
            assertEquals(planTask(research), llmCalls.elementAt(1).lastMessage.textContent())
            assertEquals(writeTask(OUTLINE), llmCalls.elementAt(2).lastMessage.textContent())
        }

    @Test
    fun `a program whose value isn't search results goes back to the LLM to fix`() =
        runTest(timeout = 30.seconds) {
            val executor =
                executor(program = """return "searched"""") {
                    mockLLMProgram(PROGRAM) onRequestContains "\"searched\""
                }

            val summary =
                researchAssistant(executor, mockLLM, webSearch = recordingSearch()) {
                    handleEvents {
                        onLLMCallStarting {
                            llmCalls += LLMCall(it.tools.map { t -> t.name }, it.prompt.messages.last())
                        }
                        onSubgraphExecutionCompleted { subgraphOutputs += it.subgraph.name to it.output }
                    }
                }.use { it.run(TOPIC) }

            assertEquals(SUMMARY, summary)
            assertEquals(
                listOf(CodeModeTool.DEFAULT_NAME, CodeModeTool.DEFAULT_NAME),
                llmCalls.take(2).map { it.tools.single() },
            )
            assertEquals("research" to expectedResearch(), subgraphOutputs.first())
        }

    @Test
    fun `a program that fails goes back to the LLM as an error to fix`() =
        runTest(timeout = 30.seconds) {
            val sentToLLM = ConcurrentLinkedQueue<MessagePart.Tool.Result>()
            val executor =
                executor(program = "throw new Error('no network')") {
                    mockLLMProgram(PROGRAM) onRequestContains "no network"
                }

            val summary =
                researchAssistant(executor, mockLLM, webSearch = recordingSearch()) {
                    handleEvents {
                        onLLMCallStarting {
                            sentToLLM +=
                                it.prompt.messages
                                    .flatMap { m -> m.parts }
                                    .filterIsInstance<MessagePart.Tool.Result>()
                        }
                        onSubgraphExecutionCompleted { subgraphOutputs += it.subgraph.name to it.output }
                    }
                }.use { it.run(TOPIC) }

            assertEquals(SUMMARY, summary)
            val failed = sentToLLM.first { it.tool == CodeModeTool.DEFAULT_NAME }
            assertTrue(failed.isError)
            assertEquals("research" to expectedResearch(), subgraphOutputs.first())
        }

    @Test
    fun `a supervised session that crashed in the follow-up search replays the first three and asks no LLM again`() =
        runTest(timeout = 30.seconds) {
            val crashed = AtomicBoolean()
            val search =
                recordingSearch { query ->
                    if (query == FOLLOW_UP && crashed.compareAndSet(false, true)) throw NodeCrash()
                }
            val executor = executor()
            val journal = InMemoryJournalStore()
            val checkpoints = InMemoryPersistenceStorageProvider()
            val reports = ConcurrentLinkedQueue<ProgramRunReport>()
            val assistant =
                SupervisedAgent("research-assistant", String.serializer(), String.serializer()) { topic, sessionId ->
                    researchAssistant(executor, mockLLM, webSearch = search) {
                        handleEvents {
                            onLLMCallStarting {
                                llmCalls += LLMCall(it.tools.map { t -> t.name }, it.prompt.messages.last())
                            }
                        }
                        installDurableCodeMode(DurableStorage(journal, checkpoints)) { onProgramRun { reports += it } }
                    }.use { it.run(topic, sessionId) }
                }

            val summary = LocalSupervisor(scope = backgroundScope).run(assistant, SESSION, TOPIC)

            assertEquals(SUMMARY, summary)
            // Attempt 1 ran the three searches, then crashed in the follow-up; attempt 2 replayed the three from the
            // journal and ran only the follow-up.
            assertEquals(FIRST_QUERIES.sorted(), searches.take(3).sorted())
            assertEquals(listOf(FOLLOW_UP, FOLLOW_UP), searches.drop(3))
            val runId = "$SESSION:$CALL_ID"
            val (crash, recovery) = reports.toList()
            assertIs<NodeCrash>(crash.failure)
            assertEquals(ProgramRunReport(runId, 1, null, 0, 3, false, crash.failure, unjournaledCalls = 1), crash)
            assertEquals(ProgramRunReport(runId, 2, null, 3, 1, false, null), recovery)
            // The program was asked for once; attempt 2 took it from its checkpoint.
            assertEquals(1, llmCalls.count { CodeModeTool.DEFAULT_NAME in it.tools })
            assertEquals(3, llmCalls.size)
        }

    @Test
    fun `in tool calling the LLM calls web_search itself and restates the results as Research for plan`() =
        runTest(timeout = 30.seconds) {
            val summary =
                researchAssistant(
                    toolCallingExecutor(),
                    mockLLM,
                    mode = ResearchMode.TOOL_CALLING,
                    webSearch = recordingSearch(),
                ) {
                    handleEvents {
                        onLLMCallStarting {
                            llmCalls += LLMCall(it.tools.map { t -> t.name }, it.prompt.messages.last())
                        }
                        onSubgraphExecutionCompleted { subgraphOutputs += it.subgraph.name to it.output }
                    }
                }.use { it.run(TOPIC) }

            assertEquals(SUMMARY, summary)
            val finish = SubgraphWithTaskUtils.finishTool<Outline>().name
            // Research offers web_search and its finish tool, and takes a round trip for the searches and one to
            // finish; plan and write are as in code mode.
            assertEquals(
                listOf(
                    setOf(WebSearchTools.WEB_SEARCH, finish),
                    setOf(WebSearchTools.WEB_SEARCH, finish),
                    setOf(finish),
                    setOf(finish),
                ),
                llmCalls.map { it.tools.toSet() },
            )
            assertEquals(FIRST_QUERIES.sorted(), searches.sorted())
            val research = firstResearch()
            assertEquals(
                listOf("research" to research, "plan" to OUTLINE, "write" to SUMMARY),
                subgraphOutputs.toList(),
            )
            assertEquals(planTask(research), llmCalls.elementAt(2).lastMessage.textContent())
        }

    @Test
    fun `a measured run counts each mode's LLM calls and searches, and checks the summary uses the research`() =
        runTest(timeout = 30.seconds) {
            val toolCalling = measuredRun(toolCallingExecutor(), TOPIC, ResearchMode.TOOL_CALLING, mockLLM)
            val codeMode = measuredRun(executor(), TOPIC, ResearchMode.CODE_MODE, mockLLM)

            assertTrue(toolCalling.outcome.correct)
            assertTrue(codeMode.outcome.correct)
            assertEquals(SUMMARY, codeMode.outcome.answer)
            assertEquals(4, toolCalling.stats.llmCallCount)
            assertEquals(3, codeMode.stats.llmCallCount)
            assertEquals(3, toolCalling.stats.toolRunsByName[WebSearchTools.WEB_SEARCH])
            assertEquals(4, codeMode.stats.toolRunsByName[WebSearchTools.WEB_SEARCH])
            assertEquals(1, codeMode.stats.programCount)
        }
}
