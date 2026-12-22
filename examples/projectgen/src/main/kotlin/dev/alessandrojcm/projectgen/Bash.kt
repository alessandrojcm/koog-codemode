package dev.alessandrojcm.projectgen

import java.io.File
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.pathString

/**
 * The bash to start: `bash`, or on Windows the path of Git's. Windows looks for a program in `System32` before `PATH`,
 * and the `bash.exe` there starts the Windows Subsystem for Linux, which may have no distribution installed.
 */
internal val BASH: String by lazy {
    if (System.getProperty("os.name").startsWith("Windows")) windowsBash()?.pathString ?: "bash" else "bash"
}

/** Git's bash where its installer puts it, which isn't on `PATH` by default, or else the first on `PATH` not WSL's. */
private fun windowsBash(): Path? {
    val git = System.getenv("ProgramFiles")?.let { Path(it, "Git", "bin") }
    val onPath =
        System
            .getenv("PATH")
            .orEmpty()
            .split(File.pathSeparator)
            .filter { it.isNotBlank() && WSL_DIRECTORIES.none { wsl -> it.contains(wsl, ignoreCase = true) } }
            .map { Path(it.trim('"')) }
    return (listOfNotNull(git) + onPath).map { it.resolve("bash.exe") }.firstOrNull { it.isRegularFile() }
}

/** Where Windows keeps WSL's `bash.exe`. */
private val WSL_DIRECTORIES = listOf("System32", "WindowsApps")

/**
 * Kills this process and those it started, and waits for them to end: Git's bash on Windows runs its command in a child
 * process, which would otherwise go on running.
 *
 * On Windows this can miss a program Git's bash started: one whose parent has exited is no longer among the
 * descendants, and runs until it ends by itself.
 */
internal fun Process.destroyTree() {
    val tree = descendants().toList() + toHandle()
    tree.forEach { val _ = it.destroyForcibly() }
    tree.forEach { val _ = it.onExit().join() }
}

/**
 * Deletes this temporary file, or if it can't be deleted yet, has the JVM delete it when it exits. Windows refuses
 * while a process has the file open, as a command that timed out may, and that mustn't replace the command's result.
 */
internal fun Path.deleteNowOrOnExit() {
    val file = toFile()
    if (!file.delete()) file.deleteOnExit()
}
