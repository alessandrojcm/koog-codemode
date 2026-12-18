package dev.alessandrojcm.codemode.testing

import ai.koog.agents.core.tools.Tool
import ai.koog.agents.testing.tools.MockExecutorDSLBuilder
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.CodeModeTool

/**
 * Has Koog's mock LLM answer with a call of code-mode tool [toolName] running [program], as `mockLLMToolCall` does for
 * other tools, without building a [CodeModeTool]: `mockLLMProgram("return 1") onRequestEquals "question"`.
 */
fun MockExecutorDSLBuilder.mockLLMProgram(
    program: String,
    toolCallId: String? = null,
    toolName: String = CodeModeTool.DEFAULT_NAME,
): MockExecutorDSLBuilder.ToolCallReceiver<CodeModeTool.Args> =
    mockLLMToolCall(CodeModeStandIn(toolName), CodeModeTool.Args(program), toolCallId)

/**
 * Has Koog's mock LLM answer with one response holding a call of code-mode tool [toolName] for each of [programs].
 * Koog's mock gives these calls no ids.
 */
fun MockExecutorDSLBuilder.mockLLMPrograms(
    programs: List<String>,
    toolName: String = CodeModeTool.DEFAULT_NAME,
): MockExecutorDSLBuilder.MultiToolCallReceiver<CodeModeTool.Args> =
    mockLLMToolCall(programs.map { CodeModeStandIn(toolName) to CodeModeTool.Args(it) })

/**
 * What Koog's mock needs of a code-mode tool to encode a call of it: a [Tool] with its name and arguments. The agent's
 * own [CodeModeTool] runs the call.
 */
private class CodeModeStandIn(
    name: String,
) : Tool<CodeModeTool.Args, String>(typeToken<CodeModeTool.Args>(), typeToken<String>(), name, "A code-mode tool.") {
    override suspend fun execute(args: CodeModeTool.Args): String =
        error("A mock's stand-in for code-mode tool $name doesn't run; put the CodeModeTool in the agent's registry")
}
