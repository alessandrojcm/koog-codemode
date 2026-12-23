package dev.alessandrojcm.codemode

import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType

/**
 * [CodeModeTool]'s description: what a program is, each of [tools] as a signature, and each of [inputs] as the type of
 * `inputs.<name>`.
 */
internal fun describe(
    tools: List<ToolBase<*, *>>,
    inputs: List<ProgramInput> = emptyList(),
): String =
    buildString {
        appendLine(
            "Runs a JavaScript program and returns its completion value as JSON; top-level `await` and `return` work.",
        )
        appendLine(
            "The program has no I/O. It reaches the outside only through these async functions, each taking one " +
                "object of named arguments:",
        )
        tools.forEach { tool -> appendLine(tool.signature()) }
        if (inputs.isNotEmpty()) {
            appendLine(
                "The program has these inputs in the read-only global `inputs`. Read them from there instead of " +
                    "writing their values into the program:",
            )
            inputs.forEach { input -> appendLine(input.signature()) }
        }
        append(
            "Write one program for the whole task, running independent calls together with `Promise.all`. " +
                "A tool's error is thrown in the program. `console.log` output is returned too, even if the program " +
                "fails; a failed program's result also lists the tool calls that completed before it failed.",
        )
    }

/**
 * The tool as the LLM reads it: `- tools.<name>({ <arguments> }): Promise<<result>> // <description>`, then a line for
 * each described argument.
 */
private fun ToolBase<*, *>.signature(): String {
    val parameterDocs =
        (descriptor.requiredParameters + descriptor.optionalParameters)
            .filter { it.description.isNotBlank() }
            .joinToString("") { "\n    ${it.name}: ${it.description}" }
    val description =
        descriptor.description
            .takeIf { it.isNotBlank() }
            ?.let { " // $it" }
            .orEmpty()
    return "- ${descriptor.call()}: Promise<${resultType.typeScript()}>$description$parameterDocs"
}

/** The input as the LLM reads it: `- inputs.<name>: <type> // <description>`. */
private fun ProgramInput.signature(): String {
    val about = description.takeIf { it.isNotBlank() }?.let { " // $it" }.orEmpty()
    return "- inputs.$name: $type$about"
}

/** `tools.<name>({ <arguments> })`, how a program calls the tool. */
internal fun ToolDescriptor.call(): String {
    val parameters =
        requiredParameters.map { "${it.name}: ${it.type.typeScript()}" } +
            optionalParameters.map { "${it.name}?: ${it.type.typeScript()}" }
    val arguments = if (parameters.isEmpty()) "" else parameters.joinToString(prefix = "{ ", postfix = " }")
    return "tools.$name($arguments)"
}

/** An argument's type as TypeScript. */
internal fun ToolParameterType.typeScript(): String =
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
