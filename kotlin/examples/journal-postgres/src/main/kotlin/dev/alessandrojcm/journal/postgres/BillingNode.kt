package dev.alessandrojcm.journal.postgres

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.features.sql.providers.PostgresPersistenceStorageProvider
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeStrategy
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.jdbc.JdbcJournalStore
import dev.alessandrojcm.codemode.jdbc.JdbcSchema
import dev.alessandrojcm.codemode.jdbc.JdbcSnapshotStore
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.serializer
import org.jetbrains.exposed.v1.jdbc.Database
import javax.sql.DataSource

/** Room for a few rounds of tool calls: each takes two or three node runs. */
private const val MAX_AGENT_ITERATIONS = 20

/** Small, so that a five-call program takes a snapshot before node A dies. The default is 32. */
private const val SNAPSHOT_EVERY = 2

private const val SYSTEM_PROMPT =
    "You bill customers. Do all of the work in a single program for the ${CodeModeTool.DEFAULT_NAME} tool: " +
        "charge each invoice once, one after another, and return the receipt ids. Then answer with the receipt ids."

/** The invoices to bill: customer and amount in cents. */
val INVOICES: List<Pair<String, Int>> =
    listOf("ada" to 1200, "grace" to 800, "alan" to 1500, "edsger" to 300, "barbara" to 950)

/** What the agent is asked. */
val REQUEST: String =
    "Charge these invoices (amounts in cents): " + INVOICES.joinToString { (customer, cents) -> "$customer $cents" }

/** The program the mock LLM writes: one charge per invoice, one after another. */
val PROGRAM: String =
    """
    const invoices = [${INVOICES.joinToString { (customer, cents) -> "[\"$customer\", $cents]" }}]
    const receipts = []
    for (const [customer, cents] of invoices) {
      receipts.push(await tools.charge({ customer, cents }))
    }
    return receipts
    """.trimIndent()

/** The id the mock LLM gives its `run_code` call, so the program run's run id is `<session>:call-1`. */
const val RUN_CODE_CALL_ID: String = "call-1"

/** What the mock LLM answers once the program has returned the receipts. */
const val ANSWER: String = "Charged 5 invoices: rcpt-1, rcpt-2, rcpt-3, rcpt-4, rcpt-5."

private val mockModel =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** A scripted LLM: it answers [REQUEST] with a `run_code` call of [PROGRAM], and the receipts with [ANSWER]. */
private fun mockLLM(): PromptExecutor =
    getMockExecutor {
        mockLLMProgram(PROGRAM, RUN_CODE_CALL_ID) onRequestEquals REQUEST
        mockLLMAnswer(ANSWER) onRequestContains "rcpt-5"
        mockLLMAnswer("unexpected request").asDefaultResponse
    }

/**
 * What every node shares, all in one PostgreSQL database: the program runs' journals and snapshots (the JDBC adapter's
 * `codemode_*` tables), the agent graph's checkpoints (Koog's `agent_checkpoints` table) and the example's ledger.
 */
class SharedStorage private constructor(
    /** Where program runs keep their journals. */
    val journal: JdbcJournalStore,
    /** Where program runs keep their snapshots, watched so that node A can wait for one before dying. */
    val snapshots: WatchedSnapshotStore,
    /** Where Koog's `Persistence` keeps the agent graph's checkpoints. */
    val checkpoints: PostgresPersistenceStorageProvider,
    /** The payment provider. */
    val ledger: Ledger,
) {
    /** The journals, snapshots and checkpoints, as durable code mode takes them. */
    val durable: DurableStorage = DurableStorage(journal, checkpoints, snapshots)

    companion object {
        /** Opens the storage in [dataSource] for [node], creating any table that is missing. */
        suspend fun open(
            dataSource: DataSource,
            node: String,
        ): SharedStorage {
            JdbcSchema.create(dataSource)
            val checkpoints = PostgresPersistenceStorageProvider(Database.connect(dataSource))
            checkpoints.migrate()
            val ledger = Ledger(dataSource, node)
            ledger.create()
            return SharedStorage(
                JdbcJournalStore(dataSource),
                WatchedSnapshotStore(JdbcSnapshotStore(dataSource)),
                checkpoints,
                ledger,
            )
        }
    }
}

/**
 * A [SnapshotStore] that notes the most results a snapshot it has stored covers. Snapshots are stored in the
 * background, so node A waits on [stored] before dying, to show a recovery from a snapshot every time. A real crash
 * doesn't wait: it may lose the latest snapshot, and the recovery then replays more of the journal, to the same end.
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
 * The billing agent as one node runs it: a code-mode agent whose program calls [charge] once per invoice, with Koog's
 * `Persistence` and [DurableCodeMode] on the [storage] every node shares, and a mock LLM.
 *
 * @param charge the node's `charge` tool.
 * @param storage the storage every node shares.
 * @param installFeatures more features for each agent instance, such as event handlers.
 * @param programRuns told how each execution of a durable program run ended.
 */
class BillingNode(
    charge: ChargeTool,
    private val storage: SharedStorage,
    private val installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    private val programRuns: ProgramRunListener = ProgramRunListener {},
) {
    private val codeMode = CodeModeTool(listOf(charge))
    private val executor = mockLLM()

    /**
     * What the supervisor runs: a fresh agent instance per attempt, run with the session id as Koog's, so that the
     * attempt finds the session's checkpoints and journals, whichever node wrote them.
     */
    val supervised: SupervisedAgent<String, String> =
        SupervisedAgent(NAME, String.serializer(), String.serializer()) { invoices, sessionId ->
            agent().use { it.run(invoices, sessionId) }
        }

    private fun agent(): GraphAIAgent<String, String> =
        AIAgent(
            promptExecutor = executor,
            agentConfig = AIAgentConfig(prompt("billing") { system(SYSTEM_PROMPT) }, mockModel, MAX_AGENT_ITERATIONS),
            strategy = strategy(),
            toolRegistry = codeMode.toolRegistry,
            installFeatures = {
                installFeatures()
                installDurableCodeMode(storage.durable) {
                    snapshotEvery = SNAPSHOT_EVERY
                    onProgramRun(programRuns)
                }
            },
        )

    private fun strategy() = codeModeStrategy(codeMode, "durable-billing")

    companion object {
        /** The name of [supervised]. */
        const val NAME: String = "billing"
    }
}
