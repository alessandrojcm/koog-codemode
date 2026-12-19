package dev.alessandrojcm.projectgen

import ai.koog.agents.features.eventHandler.feature.handleEvents
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import dev.alessandrojcm.examples.support.MeasuredRun
import dev.alessandrojcm.examples.support.Outcome
import dev.alessandrojcm.examples.support.measureRun
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.io.path.readText
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** Koog's example's suggestion, shortened: what `Main` generates by default, and what `Compare` generates. */
const val DEFAULT_REQUEST: String = "A Kotlin command-line hello-world app built with Gradle (Kotlin DSL)."

/**
 * The independent check's build: the machine's Gradle, not a wrapper the agent may have written, so that a project
 * passes only if it builds with the Gradle and JDK on the path.
 */
val GRADLE_BUILD: List<String> = listOf("gradle", "build", "--console=plain")

/** How long the independent check waits for a build. */
private val CHECK_TIMEOUT: Duration = 10.minutes

/** A preview of the build's output, enough for the failing task and its first error. */
private const val OUTPUT_PREVIEW = 400

/** What the independent check found: the build's exit code (`null` if it didn't run or timed out) and its output. */
class BuildCheck(
    val exitCode: Int?,
    val output: String,
) {
    /** Whether the project built. */
    val passed: Boolean get() = exitCode == 0

    override fun toString(): String =
        if (passed) "builds" else "build failed (exit ${exitCode ?: "none"}): ${output.takeLast(OUTPUT_PREVIEW)}"
}

/**
 * Runs [command] in [root] and reports how it ended, its output going to a file so that a chatty build can't fill a
 * pipe. The comparison's correctness check, independent of what the agent claims: [GRADLE_BUILD] by default.
 */
suspend fun checkBuild(
    root: Path,
    command: List<String> = GRADLE_BUILD,
    timeout: Duration = CHECK_TIMEOUT,
    io: CoroutineDispatcher = Dispatchers.IO,
): BuildCheck =
    withContext(io) {
        val output = Files.createTempFile("projectgen-check", ".log")
        try {
            val process =
                try {
                    ProcessBuilder(command)
                        .directory(root.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start()
                } catch (failure: IOException) {
                    return@withContext BuildCheck(null, "couldn't run ${command.joinToString(" ")}: $failure")
                }
            when {
                !process.waitFor(timeout.inWholeSeconds, TimeUnit.SECONDS) -> {
                    val _ = process.destroyForcibly()
                    BuildCheck(null, "timed out after $timeout")
                }

                else -> {
                    BuildCheck(process.exitValue(), output.readText())
                }
            }
        } finally {
            Files.deleteIfExists(output)
        }
    }

/**
 * Generates the project [request] describes in [mode] with [llm], in [root] (by default a fresh temporary directory),
 * and measures the run; then [check]s the project, which makes the run correct if it passes. The check is not timed:
 * only the agent's run is. A session that fails is not retried, in either mode, so that each row is one attempt; its
 * project is still checked. `Compare`'s run.
 */
suspend fun measuredRun(
    llm: Llm,
    request: String,
    mode: ProjectGenMode,
    root: Path = Files.createTempDirectory("projectgen-${mode.name.lowercase()}"),
    check: suspend (Path) -> BuildCheck = { checkBuild(it) },
): MeasuredRun {
    val run =
        measureRun { stats ->
            val agent =
                ProjectGeneratorAgent(llm, root, mode = mode, installFeatures = { handleEvents { stats.record(this) } })
            val answer =
                try {
                    LocalSupervisor(maxAttempts = 1).run(agent.supervised, "projectgen-${UUID.randomUUID()}", request)
                } catch (failure: SupervisedSessionFailedException) {
                    "Failed: ${failure.cause ?: failure}"
                }
            Outcome(answer, correct = false)
        }
    val build = check(root)
    return MeasuredRun(run.stats, run.wallTime, Outcome("${run.outcome.answer} [$root: $build]", build.passed))
}
