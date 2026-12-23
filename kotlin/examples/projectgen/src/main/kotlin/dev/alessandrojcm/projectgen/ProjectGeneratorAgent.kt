package dev.alessandrojcm.projectgen

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.AIAgentGraphStrategy
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.IdempotencyStore
import dev.alessandrojcm.codemode.durable.InMemoryIdempotencyStore
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.InMemorySnapshotStore
import dev.alessandrojcm.codemode.durable.ProgramRunListener
import dev.alessandrojcm.codemode.durable.installDurableCodeMode
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.nio.file.Path

/** As in Koog's example: generating, verifying and fixing a project takes many node runs. */
private const val MAX_AGENT_ITERATIONS = 200

private const val FINISH = "finalize_task_result"

/** How the project generator's subgraphs reach the file and command tools. */
enum class ProjectGenMode(
    internal val systemPrompt: String,
) {
    /**
     * The LLM calls the file and command tools itself, one round trip at a time, as Koog's example does. The tools
     * apply every call: this mode is not durable, and a retried attempt starts over in the same project root.
     */
    TOOL_CALLING(
        """
        You work on a software project in an initially empty project root, through tools that work on the project's
        files and directories and run bash commands. Paths are relative to the project root. Call independent tools
        together, in one response. End each task by calling $FINISH. Only call tools; don't chat.
        """.trimIndent().replace("\n", " "),
    ),

    /**
     * The LLM writes JavaScript programs for a code-mode tool, which call the file and command tools. Durable: see
     * [ProjectGeneratorAgent].
     */
    CODE_MODE(
        """
        You work on a software project in an initially empty project root, through a code-mode tool: it runs a JavaScript
        program whose tools work on the project's files and directories and run bash commands. Paths are relative to the
        project root. Do each task in as few programs as you can, ideally one, and end it by calling $FINISH. Only call
        tools; don't chat.
        """.trimIndent().replace("\n", " "),
    ),
}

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
 * Where a durable project generator keeps what outlives an attempt: program-run journals and snapshots and the graph's
 * checkpoints in [durable], and the tools' [effects]; and [programRuns], told how each of its durable program runs
 * ended, including how much of it was recovered. Every attempt of a session needs the same storage. This example keeps
 * it in memory, for a `LocalSupervisor` in one process; `examples/durable` shows the shared stores a failover between
 * nodes needs. Only code mode is durable: tool-calling mode uses none of it.
 */
class ProjectStorage(
    val durable: DurableStorage =
        DurableStorage(InMemoryJournalStore(), InMemoryPersistenceStorageProvider(), InMemorySnapshotStore()),
    val effects: IdempotencyStore = InMemoryIdempotencyStore(),
    val programRuns: ProgramRunListener = ProgramRunListener {},
)

/** The LLM an agent talks to: [executor], running [model] with [params]. */
class Llm(
    val executor: PromptExecutor,
    val model: LLModel,
    val params: LLMParams,
)

/**
 * Koog's SubgraphWithTask project generator: three subgraphs with tasks, generate, verify and fix, as in Koog's
 * `customWizardStrategy`, each doing its file and command work confined to [root], and ending with Koog's finish tool.
 * They are [resumableSubgraphWithTask] rather than Koog's own `subgraphWithTask`, which can't be resumed from a
 * checkpoint taken inside it. The graph is the same in both [modes][ProjectGenMode]; only how the subgraphs call the
 * tools differs.
 *
 * As in Koog's example, each subgraph has its own tools: generate and fix call them all, while verify calls only the
 * tools that read files and run commands. In [ProjectGenMode.CODE_MODE] the LLM writes programs that call them,
 * through [codeMode] and [verifyCodeMode]; in [ProjectGenMode.TOOL_CALLING] it calls them itself.
 *
 * Durable in code mode: `DurableCodeMode` journals every program's calls and `Persistence` checkpoints the graph,
 * both in [storage], and the tools are idempotent on the call key through its
 * [idempotency store][ProjectStorage.effects]. A session run by a supervisor that dies mid-program resumes the program
 * without asking the LLM for it again, and without applying an effect twice. In tool-calling mode, as in Koog's
 * example, nothing is journaled or checkpointed and the tools apply every call: a supervisor's retry starts the
 * session over, in a project root an earlier attempt may have written to.
 *
 * @param llm the LLM.
 * @param root the project root, the only directory the tools touch.
 * @param storage what every attempt of a session shares; unused in tool-calling mode.
 * @param onEffect told of every side effect a tool applies, before the tool answers; see [ProjectGeneratorTools].
 * @param installFeatures more features for each agent instance, such as event handlers.
 * @param mode how the LLM calls the tools.
 */
class ProjectGeneratorAgent(
    private val llm: Llm,
    root: Path,
    private val storage: ProjectStorage = ProjectStorage(),
    onEffect: suspend (Effect) -> Unit = {},
    private val installFeatures: GraphAIAgent.FeatureContext.() -> Unit = {},
    private val mode: ProjectGenMode = ProjectGenMode.CODE_MODE,
) {
    private val tools =
        ProjectGeneratorTools(
            root,
            storage.effects.takeIf { mode == ProjectGenMode.CODE_MODE },
            onEffect,
        )

    /** `run_code`, whose programs call every tool. */
    val codeMode: CodeModeTool = CodeModeTool(tools.all)

    /** [VERIFY_CODE], whose programs read files, list directories and run commands, but change no file. */
    val verifyCodeMode: CodeModeTool = CodeModeTool(tools.inspection, name = VERIFY_CODE)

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
                AIAgentConfig(
                    prompt(NAME, llm.params) { system(mode.systemPrompt) },
                    llm.model,
                    MAX_AGENT_ITERATIONS,
                ),
            strategy = strategy(),
            // The finish tool isn't registered: the subgraphs decode its calls themselves, as Koog's do.
            toolRegistry =
                when (mode) {
                    ProjectGenMode.TOOL_CALLING -> ToolRegistry { tools(tools.all) }
                    ProjectGenMode.CODE_MODE -> codeMode.toolRegistry + verifyCodeMode.toolRegistry
                },
            installFeatures = {
                installFeatures()
                if (mode == ProjectGenMode.CODE_MODE) {
                    installDurableCodeMode(storage.durable) { onProgramRun(storage.programRuns) }
                }
            },
        )

    private fun strategy(): AIAgentGraphStrategy<String, String> {
        // What each subgraph offers the LLM besides the finish tool.
        val (changing, inspecting) =
            when (mode) {
                ProjectGenMode.TOOL_CALLING -> tools.all.map { it.descriptor } to tools.inspection.map { it.descriptor }
                ProjectGenMode.CODE_MODE -> listOf(codeMode.descriptor) to listOf(verifyCodeMode.descriptor)
            }
        return strategy(NAME) {
            val generate by resumableSubgraphWithTask<String, String>("generate", changing) { generateTask(it) }
            val verify by resumableSubgraphWithTask<String, Verification>("verify", inspecting) { verifyTask(it) }
            val fix by resumableSubgraphWithTask<Verification, String>("fix", changing) { fixTask(it.feedback) }

            edge(nodeStart forwardTo generate)
            edge(generate forwardTo verify transformed { JUST_GENERATED })
            edge(verify forwardTo nodeFinish onCondition { it.successful } transformed { it.feedback })
            edge(verify forwardTo fix onCondition { !it.successful })
            edge(fix forwardTo verify transformed { JUST_FIXED })
        }
    }

    companion object {
        /** The name [supervised] is registered under. */
        const val NAME: String = "project-generator"

        /** [verifyCodeMode]'s name. */
        const val VERIFY_CODE: String = "run_verification_code"
    }
}
