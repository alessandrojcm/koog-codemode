package dev.alessandrojcm.codemode

import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.kotlinx.toKotlinxJsonElement
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.ffi.CodeModeRuntime
import dev.alessandrojcm.codemode.ffi.ProgramOutcome
import dev.alessandrojcm.codemode.ffi.ToolCallException
import dev.alessandrojcm.codemode.ffi.ToolHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.supervisorScope
import kotlinx.serialization.Serializable
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Code mode's one tool, [NAME]: its argument is a JavaScript program that calls the [leaf tools][tools] as
 * `tools.<name>(args)`, so the LLM writes a whole computation once instead of making a round trip per tool call.
 *
 * It runs only inside [nodeExecuteToolsInCodeMode], which gives it the agent's environment: every call a program makes
 * goes through that environment like a call the LLM made, so the leaf tools must be in the agent's tool registry, and
 * Koog's tool events, tracing and OpenTelemetry see each one. Use [codeModeToolSelection] to show the LLM only
 * [NAME].
 *
 * The program runs in psychoscript, a confined interpreter with no file system, network, process or timers, which this
 * library carries as a native library. A failed call reaches the program as a thrown `Error` whose message is what Koog
 * would tell the LLM, which the program may catch. [timeout], if not null, caps the program's own computing time; time
 * spent waiting for tools does not count.
 *
 * Calls run as children of the coroutine running [NAME], so they keep the agent's context and are cancelled with it; a
 * program then sees its pending calls fail. Calls the program never awaited are cancelled when it ends.
 */
public class CodeModeTool(
    tools: List<ToolDescriptor>,
    timeout: Duration? = DEFAULT_TIMEOUT,
) : SimpleTool<CodeModeTool.Args>(typeToken<Args>(), NAME, describe(tools)) {
    /** [NAME]'s argument. */
    @Serializable
    public data class Args(
        @property:LLMDescription("The JavaScript program to run.")
        val code: String,
    )

    private val toolNames = tools.map { it.name }
    private val timeoutMs =
        timeout?.let {
            require(it.isPositive()) { "timeout must be positive, was $it" }
            it.inWholeMilliseconds.toULong()
        }

    override suspend fun execute(args: Args): String {
        val environment =
            checkNotNull(currentCoroutineContext()[CodeModeEnvironment]) {
                "$NAME runs only through nodeExecuteToolsInCodeMode, which gives it the agent's environment"
            }.environment
        // A runtime per run: it is cheap to make, and its host is bound to this run's scope.
        return supervisorScope {
            val host = ScopedToolHost(this) { name, argsJson -> environment.callTool(name, argsJson) }
            val outcome = CodeModeRuntime(toolNames, host, timeoutMs).use { it.execute(args.code) }
            coroutineContext.cancelChildren()
            outcome.render()
        }
    }

    public companion object {
        /** The tool's name, as the LLM sees it. */
        public const val NAME: String = "run_code"

        /** [CodeModeTool]'s default cap on a program's own computing time. */
        public val DEFAULT_TIMEOUT: Duration = 10.seconds
    }
}

/**
 * Runs a program's call as the agent runs the LLM's: decoded, executed, encoded and reported to Koog's features by the
 * environment. Its result reaches the program as the tool's result JSON; a failure, as what the LLM would read.
 */
private suspend fun AIAgentEnvironment.callTool(
    name: String,
    argsJson: String,
): String {
    val call = MessagePart.Tool.Call(id = "${CodeModeTool.NAME}-${UUID.randomUUID()}", tool = name, args = argsJson)
    val result = executeTool(call)
    if (result.resultKind !is ToolResultKind.Success) {
        throw ToolCallException.Failed(result.output)
    }
    return result.result?.toKotlinxJsonElement()?.toString() ?: "null"
}

/**
 * Runs each call in [scope] instead of where UniFFI calls [call]: a `GlobalScope` coroutine of its own, which here only
 * waits. In a supervisor scope a failed call fails only its own `await`, which UniFFI hands to the program.
 */
private class ScopedToolHost(
    private val scope: CoroutineScope,
    private val invoke: suspend (name: String, argsJson: String) -> String,
) : ToolHost {
    override suspend fun call(
        name: String,
        argsJson: String,
    ): String = scope.async { invoke(name, argsJson) }.await()
}

/** What the LLM reads back: the value as JSON or the error, then anything the program logged. */
private fun ProgramOutcome.render(): String =
    buildString {
        val failure = error
        append(if (failure == null) valueJson.orEmpty() else "${failure.kind}: ${failure.message}")
        if (logs.isNotEmpty()) {
            appendLine()
            appendLine()
            appendLine("console output:")
            logs.joinTo(this, separator = "\n")
        }
    }

private fun describe(tools: List<ToolDescriptor>): String =
    buildString {
        appendLine(
            "Runs a JavaScript program and returns its completion value as JSON; top-level `await` and `return` work.",
        )
        appendLine(
            "The program has no I/O. It reaches the outside only through these async functions, each taking one " +
                "object of named arguments:",
        )
        tools.forEach { tool -> appendLine(tool.signature()) }
        append(
            "Write one program for the whole task, running independent calls together with `Promise.all`. " +
                "A tool's error is thrown in the program. `console.log` output is returned too.",
        )
    }

private fun ToolDescriptor.signature(): String {
    val parameters =
        requiredParameters.map { "${it.name}: ${it.type.typeScript()}" } +
            optionalParameters.map { "${it.name}?: ${it.type.typeScript()}" }
    val arguments = if (parameters.isEmpty()) "" else parameters.joinToString(prefix = "{ ", postfix = " }")
    val parameterDocs =
        (requiredParameters + optionalParameters)
            .filter { it.description.isNotBlank() }
            .joinToString("") { "\n    ${it.name}: ${it.description}" }
    return "- tools.$name($arguments): $description$parameterDocs"
}

private fun ToolParameterType.typeScript(): String =
    when (this) {
        ToolParameterType.String -> "string"
        ToolParameterType.Null -> "null"
        ToolParameterType.Integer, ToolParameterType.Float -> "number"
        ToolParameterType.Boolean -> "boolean"
        is ToolParameterType.Enum -> entries.joinToString(" | ") { "\"$it\"" }
        is ToolParameterType.List -> "Array<${itemsType.typeScript()}>"
        is ToolParameterType.AnyOf -> types.joinToString(" | ") { it.type.typeScript() }
        is ToolParameterType.Object -> properties.joinToString(prefix = "{ ", postfix = " }") { it.field(this) }
    }

private fun ToolParameterDescriptor.field(owner: ToolParameterType.Object): String {
    val optional = if (name in owner.requiredProperties) "" else "?"
    return "$name$optional: ${type.typeScript()}"
}
