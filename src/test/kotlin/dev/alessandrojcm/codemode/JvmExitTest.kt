package dev.alessandrojcm.codemode

import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.InMemorySnapshotStore
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** How long [main] may take to return. */
private val RUN_LIMIT = 60.seconds

/** How long the JVM may take to exit once [main] has returned. */
private val EXIT_LIMIT = 5.seconds

/**
 * A durable program run that snapshots after every result and then runs out of its timeout waiting on a tool, so that
 * the run is woken by this library's snapshot threads and by psychoscript's timer thread. Writes the run's error kind
 * (or its result, if it didn't fail) to the file named by its one argument, then returns. [JvmExitTest] runs it in a
 * JVM of its own.
 */
suspend fun main(args: Array<String>) {
    val probe = ScopeProbe()
    val durable =
        DurableProgramRun(InMemoryJournalStore(), "exit-run", snapshots = InMemorySnapshotStore(), snapshotEvery = 1)
    val codeMode = CodeModeTool(probe.asTools().map { it.descriptor }, CodeModeLimits(timeout = 1.seconds))
    val program =
        """
        for (let i = 0; i < 3; i++) await tools.coroutineName()
        return await tools.hang()
        """.trimIndent()
    val result =
        withContext(CodeModeEnvironment(RecordingEnvironment(probe)) + durable) {
            codeMode.run(CodeModeTool.Args(program))
        }
    Path.of(args.single()).writeText((result as? ProgramResult.Failure)?.kind ?: result.render())
}

class JvmExitTest {
    @Test
    fun `a JVM that ran code mode exits when main returns`() {
        val directory = Files.createTempDirectory("jvm-exit")
        val result = directory.resolve("result")
        val log = directory.resolve("log")
        val process =
            ProcessBuilder(
                ProcessHandle
                    .current()
                    .info()
                    .command()
                    .orElseThrow(),
                "--enable-native-access=ALL-UNNAMED",
                "-cp",
                System.getProperty("java.class.path"),
                "dev.alessandrojcm.codemode.JvmExitTestKt",
                result.toString(),
            ).redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .start()
        try {
            val started = TimeSource.Monotonic.markNow()
            while (process.isAlive && !result.exists() && started.elapsedNow() < RUN_LIMIT) {
                Thread.sleep(POLL_MS)
            }
            assertTrue(result.exists(), "main did not finish:\n${log.readText()}")
            assertTrue(
                process.waitFor(EXIT_LIMIT.inWholeMilliseconds, TimeUnit.MILLISECONDS),
                "the JVM was still running $EXIT_LIMIT after main returned",
            )
            assertEquals(0, process.exitValue(), log.readText())
            assertEquals("TimeoutExceeded", result.readText(), "the run did not time out")
        } finally {
            val _ = process.destroyForcibly()
            listOf(result, log, directory).forEach { val _ = it.deleteIfExists() }
        }
    }

    private companion object {
        const val POLL_MS = 50L
    }
}
