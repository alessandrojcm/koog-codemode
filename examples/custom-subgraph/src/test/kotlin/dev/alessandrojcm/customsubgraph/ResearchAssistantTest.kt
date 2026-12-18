package dev.alessandrojcm.customsubgraph

import ai.koog.agents.ext.agent.SubgraphWithTaskUtils
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.MockExecutorDSLBuilder
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val TOPIC = "the history of artificial intelligence"
private const val SESSION = "research-1"
private const val CALL_ID = "call-research"
private const val FOLLOW_UP = "Dartmouth workshop"
private const val SUMMARY = "AI has had booms and winters since Dartmouth."

private val FIRST_QUERIES = listOf("history of AI", "AI winter", "deep learning")

private val FIRST_QUERIES_JS = FIRST_QUERIES.joinToString(prefix = "[", postfix = "]") { "\"$it\"" }

/** Three searches at once, then a follow-up search once they are in, returning all four results. */
private val PROGRAM =
    """
    const first = await Promise.all(
      $FIRST_QUERIES_JS.map((query) => tools.web_search({ query })),
    )
    const followUp = await tools.web_search({ query: "$FOLLOW_UP" })
    return [...first, followUp]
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
    extra: MockExecutorDSLBuilder.(CodeModeTool) -> Unit = {},
) = getMockExecutor {
    val codeMode = researchCodeModeTool(WebSearchTools())
    // Durable mode needs the call's id, which the mock keeps only on exact matches.
    mockLLMToolCall(codeMode, CodeModeTool.Args(program), CALL_ID) onRequestEquals researchTask(TOPIC)
    mockLLMToolCall(SubgraphWithTaskUtils.finishTool<Outline>(), OUTLINE) onRequestContains "structured outline"
    mockLLMToolCall(SubgraphWithTaskUtils.finishTool<String>(), SUMMARY) onRequestContains "informative summary"
    extra(codeMode)
    mockLLMAnswer("unexpected request").asDefaultResponse
}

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
                researchAssistant(executor(), model, webSearch = recordingSearch()) {
                    handleEvents {
                        onLLMCallStarting {
                            llmCalls += LLMCall(it.tools.map { t -> t.name }, it.prompt.messages.last())
                        }
                        onSubgraphExecutionCompleted { subgraphOutputs += it.subgraph.name to it.output }
                    }
                }.use { it.run(TOPIC) }

            assertEquals(SUMMARY, summary)
            val finish = SubgraphWithTaskUtils.finishTool<Outline>().name
            assertEquals(listOf(listOf(CodeModeTool.NAME), listOf(finish), listOf(finish)), llmCalls.map { it.tools })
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
                executor(program = """return "searched"""") { codeMode ->
                    mockLLMToolCall(codeMode, CodeModeTool.Args(PROGRAM)) onRequestContains "\"searched\""
                }

            val summary =
                researchAssistant(executor, model, webSearch = recordingSearch()) {
                    handleEvents {
                        onLLMCallStarting {
                            llmCalls += LLMCall(it.tools.map { t -> t.name }, it.prompt.messages.last())
                        }
                        onSubgraphExecutionCompleted { subgraphOutputs += it.subgraph.name to it.output }
                    }
                }.use { it.run(TOPIC) }

            assertEquals(SUMMARY, summary)
            assertEquals(listOf(CodeModeTool.NAME, CodeModeTool.NAME), llmCalls.take(2).map { it.tools.single() })
            assertEquals("research" to expectedResearch(), subgraphOutputs.first())
        }

    @Test
    fun `a program that fails goes back to the LLM as an error to fix`() =
        runTest(timeout = 30.seconds) {
            val sentToLLM = ConcurrentLinkedQueue<MessagePart.Tool.Result>()
            val executor =
                executor(program = "throw new Error('no network')") { codeMode ->
                    mockLLMToolCall(codeMode, CodeModeTool.Args(PROGRAM)) onRequestContains "no network"
                }

            val summary =
                researchAssistant(executor, model, webSearch = recordingSearch()) {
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
            val failed = sentToLLM.first { it.tool == CodeModeTool.NAME }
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
                    researchAssistant(executor, model, webSearch = search) {
                        install(Persistence) { storage = checkpoints }
                        install(DurableCodeMode) {
                            this.journal = journal
                            onProgramRun { reports += it }
                        }
                        handleEvents {
                            onLLMCallStarting {
                                llmCalls += LLMCall(it.tools.map { t -> t.name }, it.prompt.messages.last())
                            }
                        }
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
            assertEquals(1, llmCalls.count { CodeModeTool.NAME in it.tools })
            assertEquals(3, llmCalls.size)
        }
}
