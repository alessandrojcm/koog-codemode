package dev.alessandrojcm.durable

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.builder.subgraph
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.PersistenceStorageProvider
import ai.koog.agents.snapshot.providers.file.JVMFilePersistenceStorageProvider
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeToolSelection
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.jdbc.JdbcJournalStore
import dev.alessandrojcm.codemode.jdbc.JdbcSnapshotStore
import dev.alessandrojcm.codemode.nodeExecuteToolsInCodeMode
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.serialization.builtins.serializer
import java.nio.file.Path
import javax.sql.DataSource

/** Room for a few rounds of tool calls: each takes two or three node runs. */
private const val MAX_AGENT_ITERATIONS = 20

private const val SYSTEM_PROMPT =
    "Do all arithmetic by writing a single program for the ${CodeModeTool.NAME} tool that calls the tools, " +
        "then answer with its result."

/**
 * Where a durable agent keeps what outlives a node: program-run journals and snapshots for [DurableCodeMode], and the
 * agent graph's checkpoints for Koog's `Persistence`. Every node that may run the agent's sessions needs the same
 * storage.
 *
 * @property journal where program runs keep their journals.
 * @property snapshots where program runs keep their snapshots; `null` for none.
 * @property checkpoints where `Persistence` keeps the agent graph's checkpoints.
 * @property snapshotEvery how many results a program run delivers between two snapshots.
 */
class DurableStorage(
    val journal: JournalStore,
    val snapshots: SnapshotStore?,
    val checkpoints: PersistenceStorageProvider<*>,
    val snapshotEvery: Int = DurableProgramRun.DEFAULT_SNAPSHOT_EVERY,
) {
    companion object {
        /**
         * Journals and snapshots in PostgreSQL through [dataSource], whose tables `JdbcSchema.create` has made, and
         * checkpoints as files under [checkpointsDir], a directory every node can reach.
         */
        fun postgres(
            dataSource: DataSource,
            checkpointsDir: Path,
            snapshotEvery: Int = DurableProgramRun.DEFAULT_SNAPSHOT_EVERY,
        ): DurableStorage =
            DurableStorage(
                JdbcJournalStore(dataSource),
                JdbcSnapshotStore(dataSource),
                JVMFilePersistenceStorageProvider(checkpointsDir),
                snapshotEvery,
            )
    }
}

/**
 * An agent that does arithmetic in code mode, durably: the LLM writes one program calling [adder], and if the node
 * running the agent dies mid-program, another node's attempt resumes the agent graph from its last checkpoint and the
 * program from its journal (and latest snapshot), without asking the LLM for the program again.
 *
 * Make one per node, each with its own [executor] and [adder] and the same [storage]. Register [supervised] on every
 * node's Temporal worker, and run sessions with a supervisor.
 *
 * @param executor the node's LLM client.
 * @param model the LLM.
 * @param adder the node's `add` tool.
 * @param storage the storage every node shares.
 * @param installFeatures more features for each agent instance, such as event handlers.
 * @param programRuns told how each durable program run ended, including how much of it was recovered.
 */
class SummingAgent(
    private val executor: PromptExecutor,
    private val model: LLModel,
    private val adder: Adder,
    private val storage: DurableStorage,
    private val installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    private val programRuns: ProgramRunListener = ProgramRunListener {},
) {
    /** The code-mode tool, whose program calls [adder]. */
    val codeMode: CodeModeTool = CodeModeTool(listOf(adder.descriptor))

    /** What a supervisor runs: a fresh agent instance per attempt, run with the session id as Koog's. */
    val supervised: SupervisedAgent<String, String> =
        SupervisedAgent(NAME, String.serializer(), String.serializer()) { question, sessionId ->
            agent().use { it.run(question, sessionId) }
        }

    /** A new agent instance. */
    fun agent(): GraphAIAgent<String, String> =
        AIAgent(
            promptExecutor = executor,
            agentConfig =
                AIAgentConfig(prompt("summing") { system(SYSTEM_PROMPT) }, model, MAX_AGENT_ITERATIONS),
            strategy = strategy(),
            toolRegistry =
                ToolRegistry {
                    tool(adder)
                    tool(codeMode)
                },
            installFeatures = {
                install(Persistence) {
                    storage = this@SummingAgent.storage.checkpoints
                    enableAutomaticPersistence = true
                }
                install(DurableCodeMode) {
                    journal = this@SummingAgent.storage.journal
                    snapshots = this@SummingAgent.storage.snapshots
                    snapshotEvery = this@SummingAgent.storage.snapshotEvery
                    onProgramRun(programRuns)
                }
                installFeatures()
            },
        )

    private fun strategy() =
        strategy<String, String>("durable-summing") {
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

    companion object {
        /** The name [supervised] is registered under on every node. */
        const val NAME: String = "summing"
    }
}
