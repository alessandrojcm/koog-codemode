package dev.alessandrojcm.codemode

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

/** How much of a wrong argument's value an error quotes. */
private const val MAX_QUOTED_VALUE_CHARS = 40

/**
 * How Kotlin reflection's `callBy` starts the message it throws for an argument left out, which is how a `ToolSet`
 * method's call fails without one: Koog decodes those arguments one by one and never misses one itself.
 */
private const val NO_ARGUMENT = "No argument provided for a required parameter"

/**
 * Whether a tool's [failure] means it could not take its arguments, rather than that it ran and failed: its decoder
 * threw (a `@Serializable` arguments class decoding a wrong, missing or unknown field, or a `ToolSet` method's
 * argument of the wrong type), or a `ToolSet` method was called without an argument it has no default for.
 *
 * Koog marks every argument of a `ToolSet` method required, those with a default too, so a call that leaves one out
 * may run, and fail for its own reasons; that failure keeps the tool's message.
 */
internal fun isArgumentFailure(failure: Throwable): Boolean =
    when (failure) {
        is SerializationException -> true
        is IllegalArgumentException -> failure.message.orEmpty().startsWith(NO_ARGUMENT)
        else -> false
    }

/**
 * How [argsJson], a program's arguments to this tool, don't match its signature, in the signature's terms: the
 * missing, mistyped and unknown arguments, each with its path and expected type. `null` if they match.
 *
 * For example: `tools.add({ a: number, b: number }) was called with arguments that don't match its signature:
 * "b" is missing (number); "c" is not an argument.`
 */
internal fun ToolDescriptor.argumentError(argsJson: String): String? {
    val args = parseObject(argsJson) ?: JsonObject(emptyMap())
    val parameters = requiredParameters + optionalParameters
    val required = requiredParameters.map { it.name }.toSet()
    val known = parameters.map { it.name }.toSet()
    val problems =
        parameters.flatMap { parameter ->
            val value = args[parameter.name]
            when {
                value != null -> {
                    parameter.type.mismatches(value, parameter.name)
                }

                parameter.name in required -> {
                    listOf(
                        "\"${parameter.name}\" is missing (${parameter.type.typeScript()})",
                    )
                }

                else -> {
                    emptyList()
                }
            }
        } +
            args.keys.filter { it !in known }.map { "\"$it\" is not an argument" }
    return problems
        .takeIf { it.isNotEmpty() }
        ?.let { "${call()} was called with arguments that don't match its signature: ${it.joinToString("; ")}." }
}

private fun parseObject(json: String): JsonObject? =
    try {
        Json.parseToJsonElement(json) as? JsonObject
    } catch (_: SerializationException) {
        null
    }

/** Where [value], at [path], doesn't match this type: empty if it does. */
private fun ToolParameterType.mismatches(
    value: JsonElement,
    path: String,
): List<String> =
    when (this) {
        is ToolParameterType.List -> {
            if (value is JsonArray) {
                value.flatMapIndexed { index, item -> itemsType.mismatches(item, "$path[$index]") }
            } else {
                listOf(wrongType(path, value))
            }
        }

        is ToolParameterType.Object -> {
            if (value is JsonObject) {
                objectMismatches(value, path)
            } else {
                listOf(wrongType(path, value))
            }
        }

        is ToolParameterType.AnyOf -> {
            if (types.any { it.type.mismatches(value, path).isEmpty() }) emptyList() else listOf(wrongType(path, value))
        }

        ToolParameterType.Null,
        ToolParameterType.String,
        ToolParameterType.Boolean,
        ToolParameterType.Float,
        ToolParameterType.Integer,
        is ToolParameterType.Enum,
        -> {
            if (value is JsonPrimitive && accepts(value)) emptyList() else listOf(wrongType(path, value))
        }
    }

private fun ToolParameterType.Object.objectMismatches(
    value: JsonObject,
    path: String,
): List<String> {
    val declared = properties.associateBy { it.name }
    val missing =
        requiredProperties
            .filter { it !in value }
            .map { name -> "\"$path.$name\" is missing (${declared[name]?.type?.typeScript() ?: UNKNOWN_TYPE})" }
    val fields =
        value.flatMap { (name, field) ->
            val type = declared[name]?.type ?: additionalPropertiesType
            when {
                type != null -> type.mismatches(field, "$path.$name")
                additionalProperties == true -> emptyList()
                else -> listOf("\"$path.$name\" is not a field of ${typeScript()}")
            }
        }
    return missing + fields
}

/** Whether this scalar type accepts [value]; a type that isn't a scalar accepts none. */
private fun ToolParameterType.accepts(value: JsonPrimitive): Boolean =
    when (this) {
        ToolParameterType.Null -> value is JsonNull
        ToolParameterType.String -> value.isString
        ToolParameterType.Boolean -> !value.isString && value.booleanOrNull != null
        ToolParameterType.Float -> !value.isString && value.doubleOrNull != null
        ToolParameterType.Integer -> !value.isString && value.doubleOrNull?.let { it % 1.0 == 0.0 } == true
        is ToolParameterType.Enum -> value.isString && value.content in entries
        is ToolParameterType.List, is ToolParameterType.Object, is ToolParameterType.AnyOf -> false
    }

private fun ToolParameterType.wrongType(
    path: String,
    value: JsonElement,
): String {
    val quoted = value.toString()
    val shown = if (quoted.length > MAX_QUOTED_VALUE_CHARS) quoted.take(MAX_QUOTED_VALUE_CHARS) + "…" else quoted
    val expected = if (this == ToolParameterType.Integer) "an integer" else typeScript()
    return "\"$path\" must be $expected, got $shown (${value.jsTypeOf()})"
}

/** What `typeof` would say of [this] in the program, with `null` and arrays told apart. */
private fun JsonElement.jsTypeOf(): String =
    when (this) {
        is JsonNull -> {
            "null"
        }

        is JsonArray -> {
            "array"
        }

        is JsonObject -> {
            "object"
        }

        is JsonPrimitive -> {
            when {
                isString -> "string"
                booleanOrNull != null -> "boolean"
                else -> "number"
            }
        }
    }
