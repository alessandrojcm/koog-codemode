package dev.alessandrojcm.projectgen

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.ext.agent.SubgraphWithTaskUtils
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.serialization.typeToken
import ai.koog.utils.io.use
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val REQUEST = "A Kotlin hello-world app built with Gradle."
private const val SESSION = "session-1"
private const val ANSWER = "The project is complete."
private const val MAIN_KT = "src/main/kotlin/Main.kt"
private const val MAIN_KT_CONTENT = "fun main() = Unit"

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools, LLMCapability.ToolChoice),
        contextLength = 100_000,
    )

/**
 * What Koog's mock needs to encode a call of one of the project generator's tools: its name, and arguments as a map, so
 * that one response can call tools whose arguments differ in type. The agent's own tools run the calls.
 */
private class StandIn(
    name: String,
) : Tool<Map<String, String>, String>(typeToken<Map<String, String>>(), typeToken<String>(), name, "A stand-in.") {
    override suspend fun execute(args: Map<String, String>): String = error("The stand-in for $name doesn't run")
}

private fun call(
    tool: String,
    vararg args: Pair<String, String>,
): Pair<Tool<Map<String, String>, *>, Map<String, String>> = StandIn(tool) to args.toMap()

/**
 * The LLM of a tool-calling session: it creates the source directory, then the files, then finishes; the verification
 * reads the main file and finds the project complete. Each response matches the last message: a task, or tool results
 * that end with an `echo` saying how far it got.
 */
private fun toolCallingLLM(): PromptExecutor =
    getMockExecutor {
        mockLLMToolCall(
            listOf(
                call("create_directory", "path" to "src/main/kotlin"),
                call("run_bash_command", "command" to "echo dir-ready"),
            ),
        ) onRequestEquals generateTask(REQUEST)
        mockLLMToolCall(
            listOf(
                call("create_file", "path" to "settings.gradle.kts", "content" to "rootProject.name = rootDir.name"),
                call("create_file", "path" to "build.gradle.kts", "content" to "plugins { java }"),
                call("create_file", "path" to MAIN_KT, "content" to MAIN_KT_CONTENT),
                call("run_bash_command", "command" to "echo generation done"),
            ),
        ) onRequestContains "dir-ready"
        mockLLMToolCall(SubgraphWithTaskUtils.finishTool<String>(), "Generated the app") onRequestContains
            "generation done"
        mockLLMToolCall(
            listOf(call("read_file", "path" to MAIN_KT), call("run_bash_command", "command" to "echo verified")),
        ) onRequestEquals verifyTask(JUST_GENERATED)
        mockLLMToolCall(SubgraphWithTaskUtils.finishTool<Verification>(), Verification(true, ANSWER)) onRequestContains
            "verified"
        mockLLMAnswer("unexpected request").asDefaultResponse
    }

/** Generate (three LLM calls) and verify (two). */
private const val LLM_CALLS = 5

/** The tools the LLM called: two, four, then two. */
private const val TOOL_RUNS = 8

/** The tool calls in the LLM's responses: [TOOL_RUNS], and the two finish calls. */
private const val LLM_TOOL_CALLS = TOOL_RUNS + 2

class ToolCallingTest {
    private val root = Files.createTempDirectory("projectgen-test")

    @AfterTest
    @OptIn(ExperimentalPathApi::class)
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `in tool-calling mode, the LLM calls the file and command tools itself, through the live run's path`() =
        runTest {
            val log = ConcurrentLinkedQueue<String>()

            val answer =
                generateProject(
                    Llm(toolCallingLLM(), model, LLMParams()),
                    root,
                    REQUEST,
                    log::add,
                    ProjectGenMode.TOOL_CALLING,
                )

            assertEquals(ANSWER, answer)
            assertEquals(MAIN_KT_CONTENT, root.resolve(MAIN_KT).readText())
            // Each subgraph offers the LLM its tools themselves and the finish tool; the verification's only read.
            val offered = log.filter { it.startsWith("LLM call") }.map { it.substringAfter("offering ") }
            val generate =
                "[create_directory, create_file, delete_file, delete_directory, read_file, ls_directory, " +
                    "run_bash_command, finalize_task_result]"
            val verify = "[read_file, ls_directory, run_bash_command, finalize_task_result]"
            assertEquals(listOf(generate, generate, generate, verify, verify), offered, "$log")
            assertFalse(log.any { it.startsWith("run_code") || it.startsWith("program run") }, "$log")
            assertEquals(3, log.count { it.startsWith("  create_file {") }, "$log")
        }

    @Test
    fun `the tools apply every call in tool-calling mode, which gives them no call key`() =
        runTest {
            val effects = ConcurrentLinkedQueue<Effect>()
            val agent =
                ProjectGeneratorAgent(
                    Llm(toolCallingLLM(), model, LLMParams()),
                    root,
                    onEffect = { effects += it },
                    mode = ProjectGenMode.TOOL_CALLING,
                )

            val answer = agent.agent().use { it.run(REQUEST, SESSION) }

            assertEquals(ANSWER, answer)
            // Every effect, the echoes too, as run_bash_command has side effects; none under a call key.
            assertEquals(7, effects.size, "$effects")
            assertTrue(effects.all { it.callKey == null }, "$effects")
        }

    @Test
    fun `Compare's run measures a tool-calling run and checks its project independently`() =
        runTest {
            val llm = Llm(toolCallingLLM(), model, LLMParams())
            val builds = listOf("bash", "-c", "test -f settings.gradle.kts && test -f $MAIN_KT")

            val run =
                measuredRun(llm, REQUEST, ProjectGenMode.TOOL_CALLING, root) { checkBuild(it, builds) }

            assertTrue(run.outcome.correct, run.outcome.answer)
            assertTrue(run.outcome.answer.startsWith(ANSWER), run.outcome.answer)
            assertEquals(LLM_CALLS, run.stats.llmCallCount)
            assertEquals(LLM_TOOL_CALLS, run.stats.llmToolCallCount)
            assertEquals(TOOL_RUNS, run.stats.toolRunCount)
            assertEquals(0, run.stats.programCount)
        }

    @Test
    fun `a run whose project fails the independent check is incorrect, whatever the agent concluded`() =
        runTest {
            val llm = Llm(toolCallingLLM(), model, LLMParams())

            val run =
                measuredRun(llm, REQUEST, ProjectGenMode.TOOL_CALLING, root) {
                    checkBuild(it, listOf("bash", "-c", "test -f README.md"))
                }

            assertFalse(run.outcome.correct, run.outcome.answer)
            assertTrue(run.outcome.answer.startsWith(ANSWER), run.outcome.answer)
        }
}
