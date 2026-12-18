package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.agent.entity.ToolSelectionStrategy
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.ext.agent.SubgraphWithTaskUtils
import ai.koog.agents.ext.agent.subgraphWithTask
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.MockExecutorDSLBuilder
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.durable.DurableCodeModeSetupException
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val SESSION = "session-1"
private const val TASK = "What is (10 + 20) * 2?"

/** (10 + 20) * 2 in two dependent calls. */
private const val PROGRAM = "return tools.multiply({ a: await tools.plus({ a: 10, b: 20 }), b: 2 })"

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** What `subgraphWithTask`'s finish tool takes: the task's answer. */
@Serializable
private data class Answer(
    val value: Double,
)

/** Koog's own `subgraphWithTask`, given only [codeMode] as its tools: the LLM writes programs, then calls finish. */
private fun subgraphWithTaskStrategy(codeMode: CodeModeTool): AIAgentGraphStrategy<String, Answer> =
    strategy("subgraph-with-task") {
        val solve by subgraphWithTask<String, Answer>(tools = listOf(codeMode)) { it }
        nodeStart then solve then nodeFinish
    }

/** What one agent run showed: the tools the LLM was offered on each call, and the tools that started. */
private class Seen {
    val toolsOffered = ConcurrentLinkedQueue<List<String>>()
    val toolsStarted = ConcurrentLinkedQueue<String>()
    val llmCalls = AtomicInteger()
}

private fun <Output> agent(
    strategy: AIAgentGraphStrategy<String, Output>,
    toolRegistry: ToolRegistry,
    seen: Seen,
    mocks: MockExecutorDSLBuilder.() -> Unit,
    installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
): GraphAIAgent<String, Output> =
    AIAgent(
        promptExecutor = getMockExecutor { mocks() },
        agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 30),
        strategy = strategy,
        toolRegistry = toolRegistry,
        installFeatures = {
            handleEvents {
                onLLMCallStarting { event ->
                    val _ = seen.llmCalls.incrementAndGet()
                    seen.toolsOffered += event.tools.map { it.name }
                }
                onToolCallStarting { seen.toolsStarted += it.toolName }
            }
            installFeatures()
        },
    )

class CodeModeWiringTest {
    private val finish = SubgraphWithTaskUtils.finishTool<Answer>()

    private val finishAfterProgram: MockExecutorDSLBuilder.() -> Unit = {
        mockLLMProgram(PROGRAM, "call-1") onRequestEquals TASK
        mockLLMToolCall(finish, Answer(60.0), "call-2") onRequestEquals "60"
    }

    @Test
    fun `run_code runs in Koog's subgraphWithTask, its program's calls going through the agent's environment`() =
        runTest(timeout = 30.seconds) {
            val codeMode = CodeModeTool(Arithmetic().asTools())
            val seen = Seen()

            val answer =
                agent(subgraphWithTaskStrategy(codeMode), codeMode.toolRegistry, seen, finishAfterProgram).use {
                    it.run(TASK, SESSION)
                }

            assertEquals(Answer(60.0), answer)
            assertEquals(listOf(CodeModeTool.DEFAULT_NAME, finish.name), seen.toolsOffered.first())
            assertEquals(listOf(CodeModeTool.DEFAULT_NAME, "plus", "multiply"), seen.toolsStarted.toList())
        }

    @Test
    fun `a durable run_code in subgraphWithTask is journaled under its tool-call id`() =
        runTest(timeout = 30.seconds) {
            val codeMode = CodeModeTool(Arithmetic().asTools())
            val storage = DurableStorage(InMemoryJournalStore(), InMemoryPersistenceStorageProvider())

            val answer =
                agent(subgraphWithTaskStrategy(codeMode), codeMode.toolRegistry, Seen(), finishAfterProgram) {
                    installDurableCodeMode(storage)
                }.use { it.run(TASK, SESSION) }

            assertEquals(Answer(60.0), answer)
            val journal = checkNotNull(storage.journal.read("$SESSION:call-1"))
            assertEquals("""{"type":"success","value":60}""", journal.programResultJson)
            assertEquals(listOf("plus", "multiply"), journal.calls.map { it.tool })
        }

    @Test
    fun `a durable run_code that can't run safely in subgraphWithTask fails the agent run, not the LLM's tool call`() =
        runTest(timeout = 30.seconds) {
            val codeMode = CodeModeTool(Arithmetic().asTools())
            val storage = DurableStorage(InMemoryJournalStore(), InMemoryPersistenceStorageProvider())
            val seen = Seen()

            val failure =
                assertFailsWith<DurableCodeModeSetupException> {
                    // A run_code call without a tool-call id: its program run would have no stable run id.
                    agent(subgraphWithTaskStrategy(codeMode), codeMode.toolRegistry, seen, {
                        mockLLMProgram(PROGRAM) onRequestEquals TASK
                    }) { installDurableCodeMode(storage) }.use { it.run(TASK, SESSION) }
                }

            assertTrue(failure.message.orEmpty().contains("tool-call ids"), failure.message)
            assertEquals(1, seen.llmCalls.get(), "the LLM never read the failure")
            assertEquals(listOf(CodeModeTool.DEFAULT_NAME), seen.toolsStarted.toList())
        }

    @Test
    fun `an agent's code-mode tools each give their programs only their own tools, and each run is journaled`() =
        runTest(timeout = 30.seconds) {
            val tools = Arithmetic().asTools().associateBy { it.name }
            val adding = CodeModeTool(listOf(tools.getValue("plus")), name = "run_add")
            val multiplying = CodeModeTool(listOf(tools.getValue("multiply")), name = "run_multiply")
            val program = "return await tools.multiply({ a: 2, b: 3 })"
            val strategy =
                strategy<String, String>("two-code-modes") {
                    val add by subgraphWithCodeMode(adding, "add")
                    val multiply by subgraphWithCodeMode(multiplying, "multiply")
                    nodeStart then add then multiply then nodeFinish
                }
            val storage = DurableStorage(InMemoryJournalStore(), InMemoryPersistenceStorageProvider())
            val seen = Seen()

            val answer =
                agent(strategy, adding.toolRegistry + multiplying.toolRegistry, seen, {
                    mockLLMProgram(program, "call-1", adding.name) onRequestEquals TASK
                    mockLLMAnswer("couldn't add") onRequestContains "is not a function"
                    mockLLMProgram(program, "call-2", multiplying.name) onRequestEquals "couldn't add"
                    mockLLMAnswer("6") onRequestEquals "6"
                }) { installDurableCodeMode(storage) }.use { it.run(TASK, SESSION) }

            assertEquals("6", answer)
            assertEquals(
                listOf(listOf("run_add"), listOf("run_add"), listOf("run_multiply"), listOf("run_multiply")),
                seen.toolsOffered.toList(),
            )
            assertEquals(listOf("run_add", "run_multiply", "multiply"), seen.toolsStarted.toList())
            val refused = checkNotNull(storage.journal.read("$SESSION:call-1")?.programResultJson)
            val failure =
                assertIs<ProgramResult.Failure>(programResultJson.decodeFromString(ProgramResult.serializer(), refused))
            assertTrue("tools.multiply is not a function. The tools are plus." in failure.message, failure.message)
            val ran = checkNotNull(storage.journal.read("$SESSION:call-2"))
            assertEquals("""{"type":"success","value":6}""", ran.programResultJson)
        }

    @Test
    fun `a code-mode tool made from a registry lists exactly its tools, other code-mode tools left out`() {
        val other = CodeModeTool(emptyList(), name = "run_other")
        val registry =
            ToolRegistry {
                tools(Arithmetic())
                tool(other)
            }

        val codeMode = CodeModeTool(registry)

        val arithmetic = listOf("divide", "minus", "multiply", "plus")
        assertEquals(
            arithmetic + CodeModeTool.DEFAULT_NAME,
            codeMode.toolRegistry.tools
                .map { it.name }
                .sorted(),
        )
        arithmetic.forEach { assertTrue("tools.$it(" in codeMode.descriptor.description, it) }
        assertTrue("run_other" !in codeMode.descriptor.description)
    }

    @Test
    fun `a code-mode tool refuses tools it can't give its programs`() {
        val arithmetic = Arithmetic().asTools()

        val _ = assertFailsWith<IllegalArgumentException> { CodeModeTool(arithmetic + CodeModeTool(emptyList())) }
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeTool(arithmetic + arithmetic.first()) }
        val _ = assertFailsWith<IllegalArgumentException> { CodeModeTool(arithmetic, name = arithmetic.first().name) }
    }

    @Test
    fun `codeModeToolSelection shows the LLM the code-mode tool and the tools it also calls directly`() {
        val codeMode = CodeModeTool(Arithmetic().asTools())

        val selection = codeModeToolSelection(codeMode, finish.descriptor)

        assertEquals(
            listOf(codeMode.descriptor, finish.descriptor),
            assertIs<ToolSelectionStrategy.Tools>(selection).tools,
        )
    }
}
