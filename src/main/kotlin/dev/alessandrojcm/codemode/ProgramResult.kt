package dev.alessandrojcm.codemode

import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.serialization.JSONElement
import ai.koog.serialization.kotlinx.toKotlinxJsonElement
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer

/**
 * How a [CodeModeTool.NAME] program ended: its completion value, or the error that ended it, with what it logged.
 *
 * It is the [CodeModeTool]'s result, and Koog's `ReceivedToolResult.result` for a [CodeModeTool.NAME] call holds it as
 * JSON, failed or not; read it back with [programResult]. The LLM reads it as the text [render] gives.
 */
@Serializable
public sealed interface ProgramResult {
    /** What the program wrote with `console.log`, one entry per call. */
    public val logs: List<String>

    /**
     * What the LLM reads: the value as JSON, or `<kind>: <message>` and, for a limit, a `Limit:` line naming it; then,
     * if the program logged anything, a blank line, `console output:` and the logged lines.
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
     * or was aborted.
     *
     * @property kind psychoscript's error kind: `ParseError`, `ExecutionFailure` for an uncaught exception, a limit's
     *   kind such as `TimeoutExceeded` or `ToolCallLimitExceeded` (see [CodeModeLimits]), or `Aborted`, among others.
     * @property message the error's message, such as `TypeError: tools.compare is not a function.`.
     * @property limit for a limit's kind, the limit and its value as the LLM reads them, such as
     *   `maxToolCalls = 3 per program`; `null` otherwise.
     */
    @SerialName("failure")
    @Serializable
    public data class Failure(
        val kind: String,
        val message: String,
        val limit: String? = null,
        override val logs: List<String> = emptyList(),
    ) : ProgramResult

    public companion object {
        /**
         * The [ProgramResult] a [CodeModeTool.NAME] call's result holds as JSON: Koog's `ReceivedToolResult.result`,
         * or the `toolResult` Koog's `onToolCallCompleted` event carries.
         */
        public fun of(toolResult: JSONElement): ProgramResult =
            programResultJson.decodeFromJsonElement(serializer(), toolResult.toKotlinxJsonElement())
    }
}

/**
 * Thrown by [CodeModeTool] when its program failed, so that Koog reports the [CodeModeTool.NAME] call as failed: its
 * features see `onToolCallFailed` with this as the error, and the LLM's tool result has `isError = true`.
 * [nodeExecuteToolsInCodeMode] gives the LLM [result]'s [rendered text][ProgramResult.render], and puts [result] in
 * the call's `ReceivedToolResult.result`.
 */
public class ProgramFailureException(
    public val result: ProgramResult.Failure,
) : Exception(result.render())

/** The JSON a [ProgramResult] is kept in: in a tool result, and in a durable run's journal. */
internal val programResultJson: Json = Json { ignoreUnknownKeys = true }

internal fun ProgramResult.toJson(): JsonElement =
    programResultJson.encodeToJsonElement(ProgramResult.serializer(), this)

/**
 * The [ProgramResult] of this [CodeModeTool.NAME] call, failed or not, or `null` if this is another tool's result, or a
 * [CodeModeTool.NAME] call that never ran its program (for example, with arguments that didn't decode).
 */
public fun ReceivedToolResult.programResult(): ProgramResult? {
    val json = result?.takeIf { tool == CodeModeTool.NAME } ?: return null
    return ProgramResult.of(json)
}

/** The [ProgramResult]s of the [CodeModeTool.NAME] calls among these results, in order. */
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
