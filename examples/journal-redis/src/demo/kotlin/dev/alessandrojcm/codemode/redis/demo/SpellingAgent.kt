package dev.alessandrojcm.codemode.redis.demo

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.PersistenceStorageProvider
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.serialization.typeToken
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeToolSelection
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.ConcurrentHashMap

/** What the user asks; the mock LLM answers it with [PROGRAM]. */
const val QUESTION: String = "Spell the word"

/** The agent's final answer, once the program has returned `"abcd"`. */
const val ANSWER: String = "The word is abcd"

/** The id of the mock LLM's `run_code` call: with the session id, it makes the program run's run id. */
const val RUN_CODE_CALL_ID: String = "call-1"

/** Four calls, one after another, so a crash in the third leaves two journaled. */
val PROGRAM: String =
    """
    const a = await tools.step({ name: "a" })
    const b = await tools.step({ name: "b" })
    const c = await tools.step({ name: "c" })
    const d = await tools.step({ name: "d" })
    return a + b + c + d
    """.trimIndent()

/** Room for a few rounds of tool calls: each takes two or three node runs. */
private const val MAX_AGENT_ITERATIONS = 20

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** Kills the agent run, as a node dying would: Koog's environment turns an `Exception` into a tool failure. */
class NodeCrash : Error("simulated node crash")

/**
 * The demo's one tool, `step`, which returns the name it is given. The first call named [crashAt] kills the node,
 * once [beforeCrash] returns.
 */
class Steps(
    crashAt: String? = null,
    private val beforeCrash: suspend () -> Unit = {},
) : ToolBase<Steps.Args, String>(typeToken<Args>(), typeToken<String>(), "step", "Returns its name.") {
    /** `step`'s arguments. */
    @Serializable
    data class Args(
        val name: String,
    )

    private val crashes = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOfNotNull(crashAt)) }
    private val started = MutableStateFlow(emptyList<String>())

    /** The names `step` was called with, in order, across every attempt. */
    val calls: List<String> get() = started.value

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        started.update { it + args.name }
        if (crashes.remove(args.name)) {
            beforeCrash()
            throw NodeCrash()
        }
        return args.name
    }
}

/**
 * A [SnapshotStore] that notes what it has stored, so the demo can kill its node only once a snapshot is in Redis:
 * the library stores snapshots in the background.
 */
class WatchedSnapshotStore(
    private val delegate: SnapshotStore,
) : SnapshotStore by delegate {
    private val mostDelivered = MutableStateFlow(0L)

    /** The most delivered results of a snapshot this store has stored. */
    val stored: StateFlow<Long> = mostDelivered.asStateFlow()

    override suspend fun put(snapshot: ProgramSnapshot) {
        delegate.put(snapshot)
        mostDelivered.update { maxOf(it, snapshot.delivered) }
    }
}

/**
 * A code-mode agent whose program runs are durable, with their journals and snapshots in [journal] and [snapshots]
 * (Redis, in the demo), and Koog's `Persistence` checkpointing the agent graph in [checkpoints]. Every attempt of a
 * session builds a fresh agent instance and shares only those stores, as another node would.
 *
 * @param journal where program runs keep their journals.
 * @param snapshots where program runs keep their snapshots.
 * @param checkpoints where `Persistence` keeps the agent graph's checkpoints.
 * @param steps the `step` tool.
 * @param programRuns told how each program run ended, including what it replayed and resumed.
 */
class SpellingAgent(
    private val journal: JournalStore,
    private val snapshots: SnapshotStore,
    private val checkpoints: PersistenceStorageProvider<*>,
    private val steps: Steps,
    private val programRuns: ProgramRunListener = ProgramRunListener {},
) {
    private val codeMode = CodeModeTool(listOf(steps.descriptor))

    /** The mock LLM: it asks for [PROGRAM] in `run_code`, then answers once it reads the program's result. */
    private val executor =
        getMockExecutor {
            mockLLMToolCall(codeMode, CodeModeTool.Args(PROGRAM), RUN_CODE_CALL_ID) onRequestEquals QUESTION
            mockLLMAnswer(ANSWER) onRequestContains "\"abcd\""
            mockLLMAnswer("unexpected request").asDefaultResponse
        }

    /** What a supervisor runs: a fresh agent instance per attempt, run with the session id as Koog's. */
    val supervised: SupervisedAgent<String, String> =
        SupervisedAgent("speller", String.serializer(), String.serializer()) { input, sessionId ->
            agent().use { it.run(input, sessionId) }
        }

    private fun agent(): GraphAIAgent<String, String> =
        AIAgent(
            promptExecutor = executor,
            agentConfig = AIAgentConfig(prompt("speller") {}, model, MAX_AGENT_ITERATIONS),
            strategy = strategy(),
            toolRegistry =
                ToolRegistry {
                    tool(steps)
                    tool(codeMode)
                },
            installFeatures = {
                install(Persistence) {
                    storage = this@SpellingAgent.checkpoints
                    enableAutomaticPersistence = true
                }
                install(DurableCodeMode) {
                    journal = this@SpellingAgent.journal
                    snapshots = this@SpellingAgent.snapshots
                    // A snapshot after every result, so that the demo's short program shows one being used.
                    snapshotEvery = 1
                    onProgramRun(programRuns)
                }
            },
        )

    private fun strategy() =
        strategy<String, String>("durable-spelling") {
            val solve by subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
                val callLLM by nodeLLMRequest()
                val executeTools by nodeExecuteToolsInCodeMode()
                val sendToolResults by nodeLLMSendToolResults()
                edge(nodeStart forwardTo callLLM)
                edge(callLLM forwardTo executeTools onToolCalls { true })
                edge(callLLM forwardTo nodeFinish onTextMessage { true })
                edge(executeTools forwardTo sendToolResults)
                edge(sendToolResults forwardTo executeTools onToolCalls { true })
                edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
            }
            edge(nodeStart forwardTo solve)
            edge(solve forwardTo nodeFinish)
        }
}
