package dev.alessandrojcm.projectgen

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.serialization.kotlinx.toKotlinxJsonObject
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path

/**
 * Generates the project [request] describes under [root], supervised by a [LocalSupervisor] that retries a failed
 * attempt, and returns the verification's last word. Reports each LLM call, tool call, tool result and program run to
 * [log]; a `run_code` call's program is logged as written.
 */
suspend fun generateProject(
    llm: Llm,
    root: Path,
    request: String,
    sessionId: String,
    log: (String) -> Unit,
): String {
    val agent =
        ProjectGeneratorAgent(
            llm,
            root,
            installFeatures = {
                handleEvents {
                    onLLMCallStarting { log("LLM call, offering ${it.tools.map { tool -> tool.name }}") }
                    onToolCallStarting { event ->
                        if (event.context.llm.toolRegistry
                                .getToolOrNull(event.toolName) is CodeModeTool
                        ) {
                            val code =
                                event.toolArgs
                                    .toKotlinxJsonObject()["code"]
                                    ?.jsonPrimitive
                                    ?.content
                            log("${event.toolName} program:\n${code.orEmpty()}")
                        } else {
                            log("  ${event.toolName} ${event.toolArgs}")
                        }
                    }
                    onToolCallCompleted { log("  ${it.toolName} -> ${it.toolResult ?: "(none)"}") }
                    onToolCallFailed { log("  ${it.toolName} failed: ${it.message}") }
                }
            },
            programRuns = { log("program run: $it") },
        )
    return LocalSupervisor().run(agent.supervised, sessionId, request)
}
