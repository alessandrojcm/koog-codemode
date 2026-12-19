package dev.alessandrojcm.journal.memory

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeStrategy
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.InMemorySnapshotStore
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.serializer

/**
 * Room for a few rounds of tool calls: each takes two or three node runs, and an LLM calling `charge` itself may take
 * a round per invoice.
 */
private const val MAX_AGENT_ITERATIONS = 50

/** Small, so that a five-call program takes a snapshot before the crash. The default is 32. */
private const val SNAPSHOT_EVERY = 2

/** How the agent bills the invoices. */
enum class BillingMode(
    val systemPrompt: String,
) {
    /**
     * Plain Koog tool calling, the "before": the LLM calls `charge` itself, a round trip at a time, with no code mode
     * and no journal. A retried attempt starts the conversation over.
     */
    TOOL_CALLING(
        "You bill customers. Charge each invoice once, one after another, with the charge tool. " +
            "Then answer with the receipt ids.",
    ),

    /**
     * Durable code mode, the "after": the LLM writes one program that calls `charge` for each invoice, and a retried
     * attempt resumes the graph from its checkpoint and the program from its snapshot and journal.
     */
    CODE_MODE(
        "You bill customers. Do all of the work in a single program for the ${CodeModeTool.DEFAULT_NAME} tool: " +
            "charge each invoice once, one after another, and return the receipt ids. " +
            "Then answer with the receipt ids.",
    ),
}

/**
 * The LLM an agent talks to: the client, the model and its parameters.
 *
 * @property executor the LLM client.
 * @property model the LLM.
 * @property params the LLM's parameters.
 */
data class Llm(
    val executor: PromptExecutor,
    val model: LLModel,
    val params: LLMParams,
)

/**
 * What must outlive each agent instance for the next attempt to resume a session: the journals and snapshots of its
 * program runs, and the agent graph's checkpoints. Here all three are in this process's memory, so they survive a
 * crashed agent run but not this process.
 *
 * @property journal where program runs keep their journals.
 * @property snapshots where program runs keep their snapshots, watched so that the example can wait for one.
 * @property checkpoints where Koog's `Persistence` keeps the agent graph's checkpoints.
 */
class InMemoryDurability(
    val journal: InMemoryJournalStore = InMemoryJournalStore(),
    val snapshots: WatchedSnapshotStore = WatchedSnapshotStore(InMemorySnapshotStore()),
    val checkpoints: InMemoryPersistenceStorageProvider = InMemoryPersistenceStorageProvider(),
) {
    /** The three stores, as durable code mode takes them. */
    val storage: DurableStorage = DurableStorage(journal, checkpoints, snapshots)
}

/**
 * A [SnapshotStore] that notes the most results a snapshot it has stored covers. Snapshots are stored in the
 * background, so the example waits on [stored] before it crashes, to show a recovery from a snapshot every time. A real
 * crash doesn't wait: it may lose the latest snapshot, and the recovery then replays more of the journal, to the same
 * end.
 */
class WatchedSnapshotStore(
    private val store: SnapshotStore,
) : SnapshotStore by store {
    private val delivered = MutableStateFlow(0L)

    /** The most delivered results of a snapshot this store has stored. */
    val stored: StateFlow<Long> get() = delivered

    override suspend fun put(snapshot: ProgramSnapshot) {
        store.put(snapshot)
        delivered.update { maxOf(it, snapshot.delivered) }
    }
}

/**
 * An agent that bills customers, run by [LocalSupervisor][dev.alessandrojcm.codemode.supervision.LocalSupervisor],
 * which runs it again if an attempt dies.
 *
 * In [BillingMode.CODE_MODE] it is durable within this process: the LLM writes one program that calls [charge] for each
 * invoice, and the new attempt resumes the graph from its checkpoint and the program from its snapshot and journal. In
 * [BillingMode.TOOL_CALLING] the LLM calls [charge] itself, as a plain Koog agent does, and the new attempt starts
 * over: nothing records which charges the dead attempt made.
 *
 * @param llm the LLM.
 * @param charge the `charge` tool.
 * @param durability the stores every attempt shares; code mode only.
 * @param mode how the agent bills.
 * @param installFeatures more features for each agent instance, such as event handlers.
 * @param programRuns told how each execution of a durable program run ended; code mode only.
 */
class BillingAgent(
    private val llm: Llm,
    private val charge: ChargeTool,
    private val durability: InMemoryDurability = InMemoryDurability(),
    private val mode: BillingMode = BillingMode.CODE_MODE,
    private val installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    private val programRuns: ProgramRunListener = ProgramRunListener {},
) {
    /** The code-mode tool, whose program calls [charge]. Unused in [BillingMode.TOOL_CALLING]. */
    val codeMode: CodeModeTool = CodeModeTool(listOf(charge))

    /**
     * What the supervisor runs: a fresh agent instance per attempt, run with the session id as Koog's, so that the
     * attempt finds the session's checkpoints and journals.
     */
    val supervised: SupervisedAgent<String, String> =
        SupervisedAgent(NAME, String.serializer(), String.serializer()) { invoices, sessionId ->
            agent().use { it.run(invoices, sessionId) }
        }

    /** A new agent instance. */
    fun agent(): GraphAIAgent<String, String> {
        val agentConfig =
            AIAgentConfig(prompt("billing", llm.params) { system(mode.systemPrompt) }, llm.model, MAX_AGENT_ITERATIONS)
        return when (mode) {
            BillingMode.TOOL_CALLING -> {
                AIAgent(
                    promptExecutor = llm.executor,
                    agentConfig = agentConfig,
                    strategy = toolCallingStrategy(),
                    toolRegistry = ToolRegistry { tool(charge) },
                    installFeatures = installFeatures,
                )
            }

            BillingMode.CODE_MODE -> {
                AIAgent(
                    promptExecutor = llm.executor,
                    agentConfig = agentConfig,
                    strategy = codeModeStrategy(codeMode, "durable-billing"),
                    toolRegistry = codeMode.toolRegistry,
                    installFeatures = {
                        installFeatures()
                        installDurableCodeMode(durability.storage) {
                            snapshotEvery = SNAPSHOT_EVERY
                            onProgramRun(programRuns)
                        }
                    },
                )
            }
        }
    }

    companion object {
        /** The name of [supervised]. */
        const val NAME: String = "billing"
    }
}
