package dev.alessandrojcm.codemode

import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.serialization.JSONElement
import ai.koog.serialization.kotlinx.toKotlinxJsonElement
import dev.alessandrojcm.codemode.durable.RecordedResult
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer

/**
 * How a [CodeModeTool]'s program ended: its completion value, or the error that ended it, with what it logged and,
 * for an error, the tool calls that completed before it.
 *
 * It is the [CodeModeTool]'s result: a program that failed is thrown as a [ProgramFailureException] carrying it. Read
 * a code-mode call's result back with [programResult]. The LLM reads it as the text [render] gives.
 */
@Serializable
public sealed interface ProgramResult {
    /** What the program wrote with `console.log`, one entry per call. */
    public val logs: List<String>

    /**
     * What the LLM reads: the value as JSON, or `<kind>: <message>` and, for a limit, a `Limit:` line naming it, then
     * the [completed calls][Failure.calls], if any, after a blank line; then, if the program logged anything, a blank
     * line, `console output:` and the logged lines.
     *
     * The completed calls are listed one per line, as `tools.<name>(<args>) returned <result>` or
     * `tools.<name>(<args>) threw: <message>`, each cut to [MAX_RENDERED_CALL_CHARS] characters, and together to about
     * [MAX_RENDERED_CALLS_CHARS]: when they don't all fit, the latest that do are listed, and the text says how many
     * earlier ones it leaves out.
     */
    public fun render(): String =
        buildString {
            when (val result = this@ProgramResult) {
                is Success -> {
                    append(result.value.toString())
                }

                is Failure -> {
                    append(result.kind).append(": ").append(result.message)
                    result.limit?.let { append("\nLimit: ").append(it).append('.') }
                    renderCalls(result.calls)
                }
            }
            if (logs.isNotEmpty()) {
                appendLine()
                appendLine()
                appendLine("console output:")
                logs.joinTo(this, separator = "\n")
            }
        }

    /** The program completed with [value], its completion value as JSON (`undefined` as `null`). */
    @SerialName("success")
    @Serializable
    public data class Success(
        val value: JsonElement,
        override val logs: List<String> = emptyList(),
    ) : ProgramResult

    /**
     * The program failed: it didn't parse, threw an exception it didn't catch, went over one of the [CodeModeLimits],
     * or was aborted. Its [calls] say what it had done by then, so that a rewritten program needn't do it again.
     *
     * @property kind what kind of error it was: [ProgramFailureKind.PARSE_ERROR],
     *   [ProgramFailureKind.EXECUTION_FAILURE] for an uncaught exception, a limit's kind such as
     *   [ProgramFailureKind.TIMEOUT_EXCEEDED] (see [CodeModeLimits]), or [ProgramFailureKind.ABORTED], among others.
     * @property message the error's message, such as `TypeError: tools.compare is not a function.`.
     * @property limit for a limit's kind, the limit and its value as the LLM reads them, such as
     *   `maxToolCalls = 3 per program`; `null` otherwise.
     * @property calls the tool calls that completed before the program ended, in the order they completed: each tool
     *   ran, and its effects took place, whether or not the program got to use its result. A call still running when
     *   the program failed is not among them. For a durable run they are its journal's records, including those it
     *   replayed.
     */
    @SerialName("failure")
    @Serializable
    public data class Failure(
        val kind: ProgramFailureKind,
        val message: String,
        val limit: String? = null,
        override val logs: List<String> = emptyList(),
        val calls: List<Call> = emptyList(),
    ) : ProgramResult

    /**
     * A tool call a program made that completed: the tool's [result] as JSON, or the [error] the program saw thrown.
     *
     * @property tool the tool's name.
     * @property args the arguments the program passed, as JSON.
     * @property result the tool's result, `null` if it failed.
     * @property error what the program saw thrown when the tool failed (what Koog would tell the LLM); `null` if it
     *   succeeded.
     */
    @Serializable
    public data class Call(
        val tool: String,
        val args: JsonElement,
        val result: JsonElement? = null,
        val error: String? = null,
    ) {
        /** The call as [render] lists it: `tools.<tool>(<args>) returned <result>`, or `… threw: <error>`. */
        override fun toString(): String =
            if (error ==
                null
            ) {
                "tools.$tool($args) returned ${result ?: JsonNull}"
            } else {
                "tools.$tool($args) threw: $error"
            }
    }

    public companion object {
        /** The longest a [completed call][Failure.calls] is in [render]'s text, in characters. */
        public const val MAX_RENDERED_CALL_CHARS: Int = 300

        /** About the most characters [render] spends on [completed calls][Failure.calls]. */
        public const val MAX_RENDERED_CALLS_CHARS: Int = 4_000

        /**
         * The [ProgramResult] a successful code-mode call's result holds as JSON: Koog's `ReceivedToolResult.result`,
         * or the `toolResult` Koog's `onToolCallCompleted` event carries.
         */
        public fun of(toolResult: JSONElement): ProgramResult =
            programResultJson.decodeFromJsonElement(serializer(), toolResult.toKotlinxJsonElement())
    }
}

/** Lists [calls] as [ProgramResult.render] does, after a blank line; nothing if there are none. */
private fun StringBuilder.renderCalls(calls: List<ProgramResult.Call>) {
    if (calls.isEmpty()) return
    // The latest calls that fit: the program had got furthest there.
    val shown = ArrayDeque<String>()
    var used = 0
    for (call in calls.asReversed()) {
        val line = call.toString().truncated(ProgramResult.MAX_RENDERED_CALL_CHARS)
        if (used + line.length > ProgramResult.MAX_RENDERED_CALLS_CHARS) break
        shown.addFirst(line)
        used += line.length + 1
    }
    val omitted = calls.size - shown.size
    append("\n\n")
    append(calls.size).append(if (calls.size == 1) " tool call" else " tool calls")
    append(" completed before the failure, and their effects took place; reuse their results instead of calling again")
    if (omitted > 0) append(" (").append(omitted).append(" earlier not shown)")
    append(':')
    shown.forEach { append('\n').append(it) }
}

private fun String.truncated(max: Int): String = if (length <= max) this else take(max - 1) + "…"

/**
 * Thrown by [CodeModeTool] when its program failed, so that Koog reports the code-mode call as failed: its features
 * see `onToolCallFailed` with this as the error, and the LLM's tool result has `isError = true`. Its message is
 * [result]'s [rendered text][ProgramResult.render] and a line break, which the LLM reads inside Koog's message for a
 * failed tool, `Tool with name 'run_code' failed to execute due to the error: <message>!`: the line break keeps Koog's
 * closing `!` off the program's last line, such as a call's result. The call's `ReceivedToolResult` has this exception
 * as its `resultKind`'s error; read [result] from it with [programResult].
 */
public class ProgramFailureException(
    public val result: ProgramResult.Failure,
) : Exception(result.render() + "\n")

/** The JSON a [ProgramResult] is kept in: in a tool result, and in a durable run's journal. */
internal val programResultJson: Json = Json { ignoreUnknownKeys = true }

/** A completed call to [tool] with [argsJson], as [ProgramResult.Failure.calls] lists it. */
internal fun completedCall(
    tool: String,
    argsJson: String,
    result: RecordedResult,
): ProgramResult.Call =
    when (result) {
        is RecordedResult.Returned -> {
            ProgramResult
                .Call(tool, parseJsonOrText(argsJson), result = parseJsonOrText(result.json))
        }

        is RecordedResult.Threw -> {
            ProgramResult.Call(tool, parseJsonOrText(argsJson), error = result.message)
        }
    }

/** [text] as JSON, or as a JSON string if it isn't JSON: a journal written by hand may hold anything. */
private fun parseJsonOrText(text: String): JsonElement =
    try {
        Json.parseToJsonElement(text)
    } catch (_: SerializationException) {
        JsonPrimitive(text)
    }

internal fun ProgramResult.toJson(): JsonElement =
    programResultJson.encodeToJsonElement(serializer<ProgramResult>(), this)

/**
 * The [ProgramResult] of this code-mode call, failed or not, or `null` if this is another tool's result, or a code-mode
 * call that never ran its program (for example, with arguments that didn't decode).
 *
 * A failed program's result is read from its [ProgramFailureException], which Koog keeps only in memory: in a result
 * restored from a checkpoint, only a successful program's result is found.
 */
public fun ReceivedToolResult.programResult(): ProgramResult? =
    when (val kind = resultKind) {
        is ToolResultKind.Failure -> {
            (kind.error as? ProgramFailureException)?.result
        }

        is ToolResultKind.Success -> {
            // A code-mode call's arguments are [CodeModeTool.Args]: a `code` string and nothing else.
            val args = toolArgs.toKotlinxJsonElement() as? JsonObject
            val code = args?.get("code") as? JsonPrimitive
            result?.takeIf { args?.keys == setOf("code") && code?.isString == true }?.let { json ->
                try {
                    ProgramResult.of(json)
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
        }

        is ToolResultKind.ValidationError -> {
            null
        }
    }

/** The [ProgramResult]s of the code-mode calls among these results, in order. */
public fun ReceivedToolResults.programResults(): List<ProgramResult> = toolResults.mapNotNull { it.programResult() }

/**
 * The program's value decoded with [deserializer] by [json]. Throws [ProgramFailureException] if the program failed,
 * and [SerializationException] or [IllegalArgumentException] if the value doesn't decode.
 */
public fun <T> ProgramResult.decodeValue(
    deserializer: DeserializationStrategy<T>,
    json: Json = Json,
): T =
    when (this) {
        is ProgramResult.Success -> json.decodeFromJsonElement(deserializer, value)
        is ProgramResult.Failure -> throw ProgramFailureException(this)
    }

/**
 * The program's value decoded as [T] by [json]. Throws [ProgramFailureException] if the program failed, and
 * [SerializationException] or [IllegalArgumentException] if the value doesn't decode.
 */
public inline fun <reified T> ProgramResult.decodeValue(json: Json = Json): T =
    decodeValue(json.serializersModule.serializer<T>(), json)

/**
 * The program's value decoded with [deserializer] by [json], or `null` if the program failed or the value doesn't
 * decode.
 */
public fun <T : Any> ProgramResult.decodeValueOrNull(
    deserializer: DeserializationStrategy<T>,
    json: Json = Json,
): T? =
    (this as? ProgramResult.Success)?.let { success ->
        // SerializationException, which a value of the wrong shape throws, is an IllegalArgumentException.
        try {
            json.decodeFromJsonElement(deserializer, success.value)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

/** The program's value decoded as [T] by [json], or `null` if the program failed or the value doesn't decode. */
public inline fun <reified T : Any> ProgramResult.decodeValueOrNull(json: Json = Json): T? =
    decodeValueOrNull(json.serializersModule.serializer<T>(), json)
