package dev.alessandrojcm.durable

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.snapshot.providers.file.JVMFilePersistenceStorageProvider
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.codeModeStrategy
import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.jdbc.JdbcJournalStore
import dev.alessandrojcm.codemode.jdbc.JdbcSnapshotStore
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.serialization.builtins.serializer
import java.nio.file.Path
import javax.sql.DataSource

/** Room for a few rounds of tool calls: each takes two or three node runs. */
private const val MAX_AGENT_ITERATIONS = 20

private const val SYSTEM_PROMPT =
    "Do all arithmetic by writing a single program for the ${CodeModeTool.DEFAULT_NAME} tool that calls the tools, " +
        "then answer with its result."

/**
 * Durable code mode's storage on PostgreSQL: journals and snapshots through [dataSource], whose tables
 * `JdbcSchema.create` has made, and checkpoints as files under [checkpointsDir], a directory every node can reach.
 */
fun postgresStorage(
    dataSource: DataSource,
    checkpointsDir: Path,
    snapshotEvery: Int = DurableProgramRun.DEFAULT_SNAPSHOT_EVERY,
): DurableStorage =
    DurableStorage(
        JdbcJournalStore(dataSource),
        JVMFilePersistenceStorageProvider(checkpointsDir),
        JdbcSnapshotStore(dataSource),
        snapshotEvery,
    )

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
    adder: Adder,
    private val storage: DurableStorage,
    private val installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    private val programRuns: ProgramRunListener = ProgramRunListener {},
) {
    /** The code-mode tool, whose program calls [adder]. */
    val codeMode: CodeModeTool = CodeModeTool(listOf(adder))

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
            toolRegistry = codeMode.toolRegistry,
            installFeatures = {
                installFeatures()
                installDurableCodeMode(storage) { onProgramRun(programRuns) }
            },
        )

    private fun strategy() = codeModeStrategy(codeMode, "durable-summing")

    companion object {
        /** The name [supervised] is registered under on every node. */
        const val NAME: String = "summing"
    }
}
