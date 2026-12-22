package dev.alessandrojcm.projectgen

import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The comparison's correctness check, with commands standing in for the build. */
class BuildCheckTest {
    private val root = Files.createTempDirectory("projectgen-check-test")

    @AfterTest
    @OptIn(ExperimentalPathApi::class)
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun `a build that exits 0 in the project root passes`() =
        runTest {
            root.resolve("settings.gradle.kts").writeText("rootProject.name = rootDir.name")

            val check = checkBuild(root, listOf(BASH, "-c", "test -f settings.gradle.kts && echo BUILD SUCCESSFUL"))

            assertTrue(check.passed, "$check")
            assertEquals(0, check.exitCode)
            assertEquals("BUILD SUCCESSFUL\n", check.output)
        }

    @Test
    fun `a build that exits otherwise fails, with its output`() =
        runTest {
            val check = checkBuild(root, listOf(BASH, "-c", "echo 'Compilation error' >&2; exit 3"))

            assertFalse(check.passed)
            assertEquals(3, check.exitCode)
            assertTrue("Compilation error" in "$check", "$check")
        }

    @Test
    fun `a build that can't start or times out fails`() =
        runTest {
            val missing = checkBuild(root, listOf("no-such-build-tool-${System.nanoTime()}"))
            // Waits for input that never comes, in bash itself: on Windows a program it started, such as sleep, could
            // outlive the kill (see destroyTree) and keep the project's directory from being deleted.
            val slow = checkBuild(root, listOf(BASH, "-c", "read -r line"), timeout = 1.seconds)

            assertFalse(missing.passed)
            assertNull(missing.exitCode)
            assertFalse(slow.passed)
            assertTrue("timed out" in slow.output, slow.output)
        }
}
