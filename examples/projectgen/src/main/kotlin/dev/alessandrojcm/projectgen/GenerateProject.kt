package dev.alessandrojcm.projectgen

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.serialization.kotlinx.toKotlinxJsonObject
import dev.alessandrojcm.codemode.CodeModeTool
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.util.UUID

/**
 * Generates the project [request] describes under [root] in [mode], as a session of its own, supervised by a
 * [LocalSupervisor] that retries a failed attempt, and returns the verification's last word. Reports each LLM call,
 * tool call, tool result and program run to [log]; a `run_code` call's program is logged as written. `Main`'s run.
 */
suspend fun generateProject(
    llm: Llm,
    root: Path,
    request: String,
    log: (String) -> Unit,
    mode: ProjectGenMode = ProjectGenMode.CODE_MODE,
): String {
    val agent =
        ProjectGeneratorAgent(
            llm,
            root,
            ProjectStorage(programRuns = { log("program run: $it") }),
            mode = mode,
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
        )
    return LocalSupervisor().run(agent.supervised, "projectgen-${UUID.randomUUID()}", request)
}
