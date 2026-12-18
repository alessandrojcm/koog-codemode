package dev.alessandrojcm.projectgen

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.CodeModeTool
import kotlinx.serialization.Serializable
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.pathString
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What a tool with a side effect answers. */
@Serializable
data class OpResult(
    val ok: Boolean,
    val message: String? = null,
)

/** What `read_file` answers. */
@Serializable
data class ReadResult(
    val ok: Boolean,
    val content: String? = null,
    val message: String? = null,
)

/** What `ls_directory` answers. */
@Serializable
data class ListResult(
    val ok: Boolean,
    val entries: List<String>? = null,
    val message: String? = null,
)

/**
 * One side effect a tool applied: the call key it applied it under, the tool, and what it touched (a path or a
 * command).
 */
data class Effect(
    val callKey: String,
    val tool: String,
    val target: String,
)

/**
 * The results of the side effects applied so far, by call key: what makes the tools idempotent on
 * [CodeModeTool.CALL_KEY].
 *
 * A durable program run answers the calls in its journal without running them, but the call that was in flight when the
 * run died runs again on recovery with the same call key. The tools answer that call with the result it recorded the
 * first time, instead of applying the effect again, so the program gets the same result either way.
 *
 * The record and the effect are not atomic: a node dying after the effect but before the tool records it leaves an
 * effect that a recovery applies again. Closing that window needs the effect and the record in one transaction, which a
 * file system or a process can't give; a real deployment would also keep this ledger in storage every node shares.
 */
class EffectLedger {
    private val results = ConcurrentHashMap<String, OpResult>()

    /** The result recorded for [callKey], if its effect has been applied. */
    fun recorded(callKey: String): OpResult? = results[callKey]

    /**
     * Records [result] as [callKey]'s. Concurrent calls with one key don't happen: a program run makes each call key
     * once, and a supervisor runs attempts one after another.
     */
    fun record(
        callKey: String,
        result: OpResult,
    ) {
        results[callKey] = result
    }

    /** How many effects have been recorded. */
    val size: Int get() = results.size
}

/**
 * The project generator's tools, confined to [root]: Koog's example's tools, adapted to code mode. The ones with side
 * effects are idempotent on the call key through [ledger]. After applying an effect and recording it, they call
 * [onEffect], before answering; the crash test throws from it to kill a run with a call in flight.
 */
class ProjectGeneratorTools(
    root: Path,
    private val ledger: EffectLedger,
    private val onEffect: suspend (Effect) -> Unit = {},
) {
    private val absoluteRoot = root.toAbsolutePath().normalize()

    /** Every tool: programs call them all, and the agent's environment runs them. */
    val all: List<ToolBase<*, *>> =
        listOf(
            CreateDirectory(),
            CreateFile(),
            DeleteFile(),
            DeleteDirectory(),
            ReadFile(),
            ListDirectory(),
            RunCommand(),
        )

    /** Resolves [relative] against [root], refusing a path that leaves it. */
    private fun resolve(relative: String): Path {
        val resolved = absoluteRoot.resolve(relative).normalize()
        require(resolved.startsWith(absoluteRoot)) { "$relative is outside the project root" }
        return resolved
    }

    /**
     * Runs [apply] once per call key, the one in [metadata]: a call key [ledger] has a result for gets that result
     * without [apply] running. Otherwise [apply] runs, its result is recorded (a failure too, so that a recovery
     * answers it the same way), and [onEffect] hears of it.
     */
    private suspend fun effect(
        metadata: ToolCallMetadata,
        tool: String,
        target: String,
        apply: () -> OpResult,
    ): OpResult {
        val callKey =
            checkNotNull(metadata[CodeModeTool.CALL_KEY] as? String) {
                "$tool runs only in a code-mode program, which gives each call a call key"
            }
        ledger.recorded(callKey)?.let { return it }
        val result =
            try {
                apply()
            } catch (failure: IOException) {
                OpResult(ok = false, message = failure.message)
            } catch (failure: IllegalArgumentException) {
                OpResult(ok = false, message = failure.message)
            }
        ledger.record(callKey, result)
        onEffect(Effect(callKey, tool, target))
        return result
    }

    /** A path argument. */
    @Serializable
    data class PathArgs(
        @property:LLMDescription("A path relative to the project root.")
        val path: String,
    )

    /** `create_file`'s arguments. */
    @Serializable
    data class CreateFileArgs(
        @property:LLMDescription("The file's path, relative to the project root. Its directory must exist.")
        val path: String,
        @property:LLMDescription("The file's content.")
        val content: String,
    )

    /** `run_bash_command`'s arguments. */
    @Serializable
    data class CommandArgs(
        @property:LLMDescription("The bash command to run in the project root.")
        val command: String,
    )

    private inner class CreateDirectory :
        ToolBase<PathArgs, OpResult>(
            typeToken<PathArgs>(),
            typeToken<OpResult>(),
            "create_directory",
            "Creates a directory, and any missing parents, under the project root.",
        ) {
        override suspend fun execute(
            args: PathArgs,
            metadata: ToolCallMetadata,
        ): OpResult =
            effect(metadata, name, args.path) {
                Files.createDirectories(resolve(args.path))
                OpResult(ok = true)
            }
    }

    private inner class CreateFile :
        ToolBase<CreateFileArgs, OpResult>(
            typeToken<CreateFileArgs>(),
            typeToken<OpResult>(),
            "create_file",
            "Creates a file with the given content under the project root, replacing any file already there.",
        ) {
        override suspend fun execute(
            args: CreateFileArgs,
            metadata: ToolCallMetadata,
        ): OpResult =
            effect(metadata, name, args.path) {
                val file = resolve(args.path)
                if (file.parent?.isDirectory() != true) {
                    OpResult(ok = false, message = "the parent directory of ${args.path} does not exist")
                } else {
                    file.writeText(args.content)
                    OpResult(ok = true)
                }
            }
    }

    private inner class DeleteFile :
        ToolBase<PathArgs, OpResult>(
            typeToken<PathArgs>(),
            typeToken<OpResult>(),
            "delete_file",
            "Deletes a file under the project root.",
        ) {
        override suspend fun execute(
            args: PathArgs,
            metadata: ToolCallMetadata,
        ): OpResult =
            effect(metadata, name, args.path) {
                val file = resolve(args.path)
                if (!file.isRegularFile()) {
                    OpResult(ok = false, message = "${args.path} is not a file")
                } else {
                    Files.delete(file)
                    OpResult(ok = true)
                }
            }
    }

    private inner class DeleteDirectory :
        ToolBase<PathArgs, OpResult>(
            typeToken<PathArgs>(),
            typeToken<OpResult>(),
            "delete_directory",
            "Deletes a directory and everything in it under the project root.",
        ) {
        override suspend fun execute(
            args: PathArgs,
            metadata: ToolCallMetadata,
        ): OpResult =
            effect(metadata, name, args.path) {
                val dir = resolve(args.path)
                if (!dir.isDirectory() || dir == absoluteRoot) {
                    OpResult(ok = false, message = "${args.path} is not a directory under the project root")
                } else {
                    Files.walk(dir).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::delete) }
                    OpResult(ok = true)
                }
            }
    }

    private inner class ReadFile :
        Tool<PathArgs, ReadResult>(
            typeToken<PathArgs>(),
            typeToken<ReadResult>(),
            "read_file",
            "Reads a file under the project root.",
        ) {
        override suspend fun execute(args: PathArgs): ReadResult {
            val file = resolve(args.path)
            return if (file.isRegularFile()) {
                ReadResult(ok = true, content = file.readText())
            } else {
                ReadResult(ok = false, message = "${args.path} is not a file")
            }
        }
    }

    private inner class ListDirectory :
        Tool<PathArgs, ListResult>(
            typeToken<PathArgs>(),
            typeToken<ListResult>(),
            "ls_directory",
            "Lists the files and directories directly in a directory under the project root, as paths relative to it.",
        ) {
        override suspend fun execute(args: PathArgs): ListResult {
            val dir = resolve(args.path)
            return if (dir.isDirectory()) {
                val entries =
                    Files.list(dir).use { paths ->
                        paths.map { absoluteRoot.relativize(it).pathString }.sorted().toList()
                    }
                ListResult(ok = true, entries = entries)
            } else {
                ListResult(ok = false, message = "${args.path} is not a directory")
            }
        }
    }

    private inner class RunCommand :
        ToolBase<CommandArgs, OpResult>(
            typeToken<CommandArgs>(),
            typeToken<OpResult>(),
            "run_bash_command",
            "Runs a bash command in the project root, to build or test the project, and returns its output. " +
                "Don't use it to list, read or delete files: use the other tools.",
        ) {
        override suspend fun execute(
            args: CommandArgs,
            metadata: ToolCallMetadata,
        ): OpResult =
            effect(metadata, name, args.command) {
                val forbidden = FORBIDDEN_COMMANDS.firstOrNull { args.command.trimStart().startsWith(it) }
                if (forbidden != null) {
                    OpResult(ok = false, message = "$forbidden is not allowed here: use the file tools")
                } else {
                    run(args.command)
                }
            }

        /** Runs [command], its output going to a file outside the root, so that a chatty command can't fill a pipe. */
        private fun run(command: String): OpResult {
            val output = Files.createTempFile("projectgen-command", ".log")
            try {
                val process =
                    ProcessBuilder("bash", "-c", command)
                        .directory(absoluteRoot.toFile())
                        .redirectErrorStream(true)
                        .redirectOutput(output.toFile())
                        .start()
                if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    val _ = process.destroyForcibly()
                    return OpResult(ok = false, message = "timed out after $COMMAND_TIMEOUT_SECONDS s")
                }
                val exit = process.exitValue()
                return OpResult(ok = exit == 0, message = "exit $exit\n${output.readText()}")
            } finally {
                Files.deleteIfExists(output)
            }
        }
    }

    private companion object {
        const val COMMAND_TIMEOUT_SECONDS = 50L
        val FORBIDDEN_COMMANDS = listOf("rm", "ls", "cat")
    }
}
