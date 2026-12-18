package dev.alessandrojcm.projectgen

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.entity.ToolSelectionStrategy
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.ext.agent.SubgraphWithTaskUtils
import ai.koog.agents.ext.agent.subgraphWithTask
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.durable.InMemoryCallKeyLedger
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val REQUEST = "A Kotlin hello-world app built with Gradle."
private const val SESSION = "session-1"
private const val GENERATE_CALL_ID = "generate-1"
private const val ANSWER = "All files are present."

/** Generates the project, one call after another, but forgets its README. */
private val GENERATE_PROGRAM =
    """
    await tools.create_directory({ path: "src/main/kotlin" })
    await tools.create_file({ path: "settings.gradle.kts", content: 'rootProject.name = "hello"\n' })
    await tools.create_file({ path: "build.gradle.kts", content: 'plugins { kotlin("jvm") version "2.2.0" }\n' })
    await tools.create_file({ path: "src/main/kotlin/Main.kt", content: 'fun main() = println("Hello")\n' })
    return "generation done"
    """.trimIndent()

/** Reads, never writes: reports the expected files that are missing. */
private val VERIFY_PROGRAM =
    """
    const expected = ["settings.gradle.kts", "build.gradle.kts", "src/main/kotlin/Main.kt", "README.md"]
    const read = await Promise.all(expected.map(path => tools.read_file({ path })))
    const missing = expected.filter((path, i) => !read[i].ok)
    return missing.length === 0 ? "all files present" : "incomplete, missing: " + missing.join(", ")
    """.trimIndent()

private val FIX_PROGRAM =
    """
    const readme = await tools.create_file({ path: "README.md", content: "# hello\n" })
    return readme.ok ? "fix done" : "fix failed: " + readme.message
    """.trimIndent()

/** The side effects of a session: the generation's four, then the fix's one. */
private val EFFECTS =
    listOf(
        "create_directory" to "src/main/kotlin",
        "create_file" to "settings.gradle.kts",
        "create_file" to "build.gradle.kts",
        "create_file" to "src/main/kotlin/Main.kt",
        "create_file" to "README.md",
    )

/** Generate, verify (README missing), fix, verify again: two LLM calls per subgraph. */
private const val LLM_CALLS = 8

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools, LLMCapability.ToolChoice),
        contextLength = 100_000,
    )

/** An effect, and the attempt that applied it. */
private data class Applied(
    val attempt: Long?,
    val effect: Effect,
)

private class NodeCrash : Error("simulated node crash")

/**
 * The LLM of a whole session: generate the project without a README, find it missing, write it, find the project
 * complete. Each response matches the last message, a task or a program's result.
 */
private fun projectLLM(): PromptExecutor =
    getMockExecutor {
        // Only its name and argument encoding matter here, which every CodeModeTool shares.
        val codeMode = CodeModeTool(emptyList())
        val finishText = SubgraphWithTaskUtils.finishTool<String>()
        val finishVerification = SubgraphWithTaskUtils.finishTool<Verification>()
        val incomplete = Verification(successful = false, feedback = "README.md has to be written")
        val complete = Verification(successful = true, feedback = ANSWER)

        // Durable code mode needs run_code calls with ids, and only Koog's exact matches give a mocked call its id:
        // onRequestContains drops it. So run_code answers each task's exact text.
        mockLLMToolCall(codeMode, CodeModeTool.Args(GENERATE_PROGRAM), GENERATE_CALL_ID) onRequestEquals
            generateTask(REQUEST)
        // Each verification gets a call id of its own: the same id would make it the same, finished, program run.
        mockLLMToolCall(codeMode, CodeModeTool.Args(VERIFY_PROGRAM), "verify-1") onRequestEquals
            verifyTask(JUST_GENERATED)
        mockLLMToolCall(codeMode, CodeModeTool.Args(VERIFY_PROGRAM), "verify-2") onRequestEquals verifyTask(JUST_FIXED)
        mockLLMToolCall(codeMode, CodeModeTool.Args(FIX_PROGRAM), "fix-1") onRequestEquals fixTask(incomplete.feedback)
        // The finish calls need no id; they answer the programs' results.
        mockLLMToolCall(finishText, "Generated the app") onRequestContains "generation done"
        mockLLMToolCall(finishVerification, incomplete) onRequestContains "incomplete"
        mockLLMToolCall(finishText, "Wrote README.md") onRequestContains "fix done"
        mockLLMToolCall(finishVerification, complete) onRequestContains "all files present"
        mockLLMAnswer("unexpected request").asDefaultResponse
    }

class ProjectGeneratorAgentTest {
    private val root = Files.createTempDirectory("projectgen-test")

    @AfterTest
    @OptIn(ExperimentalPathApi::class)
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `generates, verifies, fixes and verifies the project, all in code mode, through the live run's path`() =
        runTest {
            val log = ConcurrentLinkedQueue<String>()

            val answer = generateProject(Llm(projectLLM(), model, LLMParams()), root, REQUEST, SESSION, log::add)

            assertEquals(ANSWER, answer)
            assertEquals("# hello\n", root.resolve("README.md").readText())
            assertTrue(root.resolve("src/main/kotlin/Main.kt").exists())
            // Each subgraph offers the LLM run_code and the finish tool, nothing else.
            val offered = log.filter { it.startsWith("LLM call") }
            assertEquals(LLM_CALLS, offered.size)
            assertTrue(offered.all { it.endsWith("[run_code, finalize_task_result]") }, "$offered")
            // The program as the LLM wrote it, and each of its calls as a tool call of its own.
            assertTrue("run_code program:\n$GENERATE_PROGRAM" in log, "$log")
            assertEquals(EFFECTS.size, log.count { it.startsWith("  create_") && " -> " !in it })
        }

    @Test
    fun `a session that crashes mid-program resumes it without asking the LLM again or redoing an effect`() =
        runTest {
            val applied = ConcurrentLinkedQueue<Applied>()
            val crashed = AtomicBoolean()
            val llmCalls = AtomicInteger()
            val reports = ConcurrentLinkedQueue<ProgramRunReport>()
            val ledger = InMemoryCallKeyLedger()
            // The node dies once build.gradle.kts is written and recorded, before create_file answers: the call is in
            // flight, its result not journaled.
            val onEffect: suspend (Effect) -> Unit = { effect ->
                applied += Applied(currentCoroutineContext()[Attempt]?.number, effect)
                if (effect.target == "build.gradle.kts" && crashed.compareAndSet(false, true)) throw NodeCrash()
            }
            val agent =
                ProjectGeneratorAgent(
                    Llm(projectLLM(), model, LLMParams()),
                    root,
                    ProjectStorage(effects = ledger),
                    onEffect = onEffect,
                    installFeatures = { handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } } },
                    programRuns = { reports += it },
                )

            val answer = LocalSupervisor(scope = backgroundScope).run(agent.supervised, SESSION, REQUEST)

            assertEquals(ANSWER, answer)
            // Every effect applied once, under a call key of its own, and none twice: attempt 2 didn't write
            // build.gradle.kts again, although its create_file call, in flight at the crash, ran again.
            assertEquals(EFFECTS, applied.map { it.effect.tool to it.effect.target })
            assertEquals(EFFECTS.size, applied.map { it.effect.callKey }.toSet().size)
            assertEquals(listOf(1L, 1L, 1L, 2L, 2L), applied.map { it.attempt })
            assertEquals(EFFECTS.size, ledger.size)
            // Attempt 2 resumed the graph from its checkpoint: no LLM call was repeated, the program wasn't asked for
            // again.
            assertEquals(LLM_CALLS, llmCalls.get())

            val runId = "$SESSION:$GENERATE_CALL_ID"
            val (died, resumed) = reports.filter { it.runId == runId }
            assertIs<NodeCrash>(died.failure)
            // create_file(build.gradle.kts) ran but was cut off before its result reached the journal.
            assertEquals(ProgramRunReport(runId, 1, null, 0, 2, false, died.failure, unjournaledCalls = 1), died)
            // The journal answered the first two calls; create_file(build.gradle.kts) ran again, answered by the
            // ledger with its first result, and the last call ran for the first time.
            assertEquals(ProgramRunReport(runId, 2, null, 2, 2, false, null), resumed)
        }

    @Test
    fun `Koog's own subgraphWithTask can't run run_code, so the LLM only reads an error`() =
        runTest {
            val tools = ProjectGeneratorTools(root, InMemoryCallKeyLedger())
            val codeMode = CodeModeTool(tools.all.map { it.descriptor })
            val executor =
                getMockExecutor {
                    mockLLMToolCall(codeMode, CodeModeTool.Args(GENERATE_PROGRAM), GENERATE_CALL_ID) onRequestContains
                        "Generate the project"
                    mockLLMToolCall(SubgraphWithTaskUtils.finishTool<String>(), "gave up", "finish-1") onRequestContains
                        "nodeExecuteToolsInCodeMode"
                    mockLLMAnswer("unexpected request").asDefaultResponse
                }
            val failures = ConcurrentLinkedQueue<String>()
            val koogStrategy =
                strategy<String, String>("koog-subgraph-with-task") {
                    val generate by subgraphWithTask<String, String>(
                        toolSelectionStrategy = ToolSelectionStrategy.Tools(listOf(codeMode.descriptor)),
                    ) { generateTask(it) }
                    nodeStart then generate then nodeFinish
                }

            val answer =
                AIAgent(
                    promptExecutor = executor,
                    agentConfig = AIAgentConfig(prompt("koog") {}, model, maxAgentIterations = 20),
                    strategy = koogStrategy,
                    toolRegistry =
                        ToolRegistry {
                            tools(tools.all)
                            tool(codeMode)
                        },
                    installFeatures = { handleEvents { onToolCallFailed { failures += it.message } } },
                ).use { it.run(REQUEST) }

            assertEquals("gave up", answer)
            assertTrue(failures.single().contains("nodeExecuteToolsInCodeMode"), "$failures")
            assertFalse(root.resolve("settings.gradle.kts").exists(), "the program never ran")
        }
}
