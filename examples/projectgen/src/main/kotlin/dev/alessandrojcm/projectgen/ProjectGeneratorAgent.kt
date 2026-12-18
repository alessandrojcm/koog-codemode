package dev.alessandrojcm.projectgen

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.snapshot.providers.PersistenceStorageProvider
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.durable.CallKeyLedger
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.InMemoryCallKeyLedger
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.InMemorySnapshotStore
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.nio.file.Path

/** As in Koog's example: generating, verifying and fixing a project takes many node runs. */
private const val MAX_AGENT_ITERATIONS = 200

private const val FINISH = "finalize_task_result"

private val SYSTEM_PROMPT =
    """
    You work on a software project in an initially empty project root, through the ${CodeModeTool.NAME} tool: a
    JavaScript program whose tools create, read, list and delete files and directories and run bash commands. Paths
    are relative to the project root. Do each task in as few programs as you can, ideally one, and end it by calling
    $FINISH. Only call tools; don't chat.
    """.trimIndent().replace("\n", " ")

/** What the verification subgraph finds. */
@Serializable
data class Verification(
    @property:LLMDescription("Whether the project is complete and builds.")
    val successful: Boolean,
    @property:LLMDescription("Every problem found, one per line; or a one-line confirmation if there is none.")
    val feedback: String,
)

/** The verification subgraph's context after the project was generated, and after it was fixed. */
internal const val JUST_GENERATED = "The project was just generated."
internal const val JUST_FIXED = "The project was just fixed."

internal fun generateTask(request: String): String =
    """
    Generate the project the user asks for, as files and directories under the project root. Create every directory a
    file needs before the file, including package directories such as src/main/kotlin/com/example. Create all files
    and directories before finishing; then call $FINISH with a one-line summary.
    The user's request: $request
    """.trimIndent()

internal fun verifyTask(context: String): String =
    """
    $context Verify the project under the project root: read its files, list its directories, and run commands that
    build it or run its tests. Don't change anything: don't create, overwrite or delete files. Then call $FINISH with
    whether the project is complete and correct, and every problem you found.
    """.trimIndent()

internal fun fixTask(feedback: String): String =
    """
    Fix the project under the project root so that all of these problems are resolved:
    $feedback
    You may create, overwrite and delete files and directories. Then call $FINISH with a one-line summary of the changes.
    """.trimIndent()

/**
 * Where a durable project generator keeps what outlives an attempt: program-run journals and snapshots for
 * [DurableCodeMode], the graph's checkpoints for Koog's `Persistence`, and the tools' [effects]. Every attempt of a
 * session needs the same storage. This example keeps it in memory, for a `LocalSupervisor` in one process;
 * `examples/durable` shows the shared stores a failover between nodes needs.
 */
class ProjectStorage(
    val journal: JournalStore = InMemoryJournalStore(),
    val snapshots: SnapshotStore? = InMemorySnapshotStore(),
    val checkpoints: PersistenceStorageProvider<*> = InMemoryPersistenceStorageProvider(),
    val effects: CallKeyLedger = InMemoryCallKeyLedger(),
)

/** The LLM an agent talks to: [executor], running [model] with [params]. */
class Llm(
    val executor: PromptExecutor,
    val model: LLModel,
    val params: LLMParams,
)

/**
 * Koog's SubgraphWithTask project generator in code mode: three subgraphs with tasks, generate, verify and fix, as in
 * Koog's `customWizardStrategy`, each doing its file and command work in `run_code` programs confined to [root], and
 * ending with Koog's finish tool.
 *
 * Koog's example gives each subgraph its own tools (verify may only read and run commands). Here every subgraph's
 * programs see all the tools, and only the task prompts keep verification read-only: an agent's tool registry holds one
 * `run_code`, and its leaf tools are fixed when [CodeModeTool] is made.
 *
 * Durable: [DurableCodeMode] journals every program's calls and `Persistence` checkpoints the graph, both in
 * [storage], and the tools are idempotent on the call key through its [effect ledger][ProjectStorage.effects]. A
 * session run by a supervisor that dies mid-program resumes the program without asking the LLM for it again, and
 * without applying an effect twice.
 *
 * @param llm the LLM.
 * @param root the project root, the only directory the tools touch.
 * @param storage what every attempt of a session shares.
 * @param onEffect told of every side effect a tool applies, before the tool answers; see [ProjectGeneratorTools].
 * @param installFeatures more features for each agent instance, such as event handlers.
 * @param programRuns told how each durable program run ended, including how much of it was recovered.
 */
class ProjectGeneratorAgent(
    private val llm: Llm,
    root: Path,
    private val storage: ProjectStorage = ProjectStorage(),
    onEffect: suspend (Effect) -> Unit = {},
    private val installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    private val programRuns: ProgramRunListener = ProgramRunListener {},
) {
    private val tools = ProjectGeneratorTools(root, storage.effects, onEffect)

    /** `run_code`, whose programs call every tool. */
    val codeMode: CodeModeTool = CodeModeTool(tools.all.map { it.descriptor })

    /** What a supervisor runs: a fresh agent instance per attempt, run with the session id as Koog's. */
    val supervised: SupervisedAgent<String, String> =
        SupervisedAgent(NAME, String.serializer(), String.serializer()) { request, sessionId ->
            agent().use { it.run(request, sessionId) }
        }

    /** A new agent instance. */
    fun agent(): GraphAIAgent<String, String> =
        AIAgent(
            promptExecutor = llm.executor,
            agentConfig =
                AIAgentConfig(prompt(NAME, llm.params) { system(SYSTEM_PROMPT) }, llm.model, MAX_AGENT_ITERATIONS),
            strategy = strategy(),
            // The finish tool isn't registered: the subgraphs decode its calls themselves, as Koog's do.
            toolRegistry =
                ToolRegistry {
                    tools(tools.all)
                    tool(codeMode)
                },
            installFeatures = {
                install(Persistence) {
                    storage = this@ProjectGeneratorAgent.storage.checkpoints
                    enableAutomaticPersistence = true
                }
                install(DurableCodeMode) {
                    journal = this@ProjectGeneratorAgent.storage.journal
                    snapshots = this@ProjectGeneratorAgent.storage.snapshots
                    onProgramRun(programRuns)
                }
                installFeatures()
            },
        )

    private fun strategy(): AIAgentGraphStrategy<String, String> =
        strategy(NAME) {
            val generate by codeModeSubgraphWithTask<String, String>("generate", codeMode) { generateTask(it) }
            val verify by codeModeSubgraphWithTask<String, Verification>("verify", codeMode) { verifyTask(it) }
            val fix by codeModeSubgraphWithTask<Verification, String>("fix", codeMode) { fixTask(it.feedback) }

            edge(nodeStart forwardTo generate)
            edge(generate forwardTo verify transformed { JUST_GENERATED })
            edge(verify forwardTo nodeFinish onCondition { it.successful } transformed { it.feedback })
            edge(verify forwardTo fix onCondition { !it.successful })
            edge(fix forwardTo verify transformed { JUST_FIXED })
        }

    companion object {
        /** The name [supervised] is registered under. */
        const val NAME: String = "project-generator"
    }
}
