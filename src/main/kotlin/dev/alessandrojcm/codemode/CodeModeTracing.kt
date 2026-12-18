package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.entity.AIAgentStorageKey
import ai.koog.agents.core.agent.entity.createStorageKey
import ai.koog.agents.core.agent.execution.AgentExecutionInfo
import ai.koog.agents.core.annotation.InternalAgentsApi
import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ContextualAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.feature.AIAgentFeature
import ai.koog.agents.core.feature.AIAgentGraphFeature
import ai.koog.agents.core.feature.config.FeatureConfig
import ai.koog.agents.core.feature.pipeline.AIAgentGraphPipeline
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.prompt.message.MessagePart
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * The Koog feature that ties each tool call a code-mode program makes to the code-mode call that ran the program, in
 * Koog's events, in OpenTelemetry and in the call's metadata:
 *
 * ```kotlin
 * installFeatures = {
 *     install(OpenTelemetry) { … }
 *     install(CodeModeTracing)
 * }
 * ```
 *
 * With it, a program's calls are made in an execution path one step below the code-mode call's: their events'
 * `executionInfo` is the code-mode call's, with its event id appended, so Koog's OpenTelemetry makes each
 * `execute_tool <tool>` span a child of the code-mode call's `execute_tool run_code` span, and an event handler links a
 * call to its program by `event.executionInfo.partName`, the code-mode call's `eventId`. The program run takes its
 * [run id][dev.alessandrojcm.codemode.durable.DurableRuns.runId] from the code-mode call's tool-call id, as a durable
 * run does, so each call key, which is the call's tool-call id in Koog's events, starts with it. And a tool reads where
 * its call came from, a [ProgramCall], with [CodeModeTool.programCallOf].
 *
 * Without it (or [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode], which does the same), a
 * program's calls are siblings of the code-mode call, in its node, and a program run's id is random: Koog gives a tool
 * no way to learn its own call's id or event.
 *
 * Install it after the features that transform the agent's environment, such as Koog's testing feature: programs'
 * calls go through the environment as the features installed before it left it. This is checked when the agent run
 * starts, before its first node: if a feature installed after it intercepts the environment's creation, the run fails
 * with a [CodeModeSetupException] naming it, which the supervisors don't retry.
 * ([DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode] only looks at the environment, and is
 * installed last.)
 *
 * It also hands each tool call's metadata to the tool in the coroutine context, so that a [CodeModeTool] finds the
 * agent's context under an environment that drops the metadata. Koog's testing feature's does, so a code-mode agent
 * tested with it needs this feature, or `DurableCodeMode`, installed after it.
 */
public class CodeModeTracing private constructor() {
    /** [CodeModeTracing]'s configuration, which has nothing to set. */
    public class Config : FeatureConfig()

    /** Installs [CodeModeTracing] into a graph agent. */
    public companion object Feature : AIAgentGraphFeature<Config, CodeModeTracing> {
        override val key: AIAgentStorageKey<CodeModeTracing> = createStorageKey("koog-codemode-tracing")

        override fun createInitialConfig(agentConfig: AIAgentConfig): Config = Config()

        override fun install(
            config: Config,
            pipeline: AIAgentGraphPipeline,
        ): CodeModeTracing {
            identifyCodeModeCalls(this, pipeline)
            pipeline.interceptAgentStarting(this) { requireInstalledAfterEnvironmentTransformers(pipeline) }
            return CodeModeTracing()
        }

        /**
         * Fails if a feature installed after [CodeModeTracing] intercepts the creation of the agent's environment:
         * programs' calls would skip whatever it makes of the environment. [DurableCodeMode] only looks at it.
         */
        private fun requireInstalledAfterEnvironmentTransformers(pipeline: AIAgentGraphPipeline) {
            val transformers =
                FeatureOrder.of(pipeline)?.environmentTransformersAfter(this, setOf(DurableCodeMode.key)).orEmpty()
            if (transformers.isNotEmpty()) {
                throw CodeModeSetupException(
                    "CodeModeTracing must be installed after the features that transform the agent's environment, " +
                        "but it was installed before ${quotedNames(transformers)}: programs' calls would go through " +
                        "the environment as it was before them. Install CodeModeTracing after them",
                )
            }
        }
    }
}

/**
 * What a code-mode tool learns about its own call from [identifyCodeModeCalls]: Koog hands a tool only its arguments
 * and metadata, not its call's id or event.
 *
 * @property toolCallId the call's tool-call id, if the LLM gave it one.
 * @property eventId the id of Koog's events for the call, and the last step of its OpenTelemetry span's path.
 * @property executionInfo where the call runs: its node's execution path.
 * @property environment the agent's environment before Koog binds it to a context, if a feature saw it made.
 */
internal class CodeModeCall(
    val toolCallId: String?,
    val eventId: String,
    val executionInfo: AgentExecutionInfo,
    val environment: AIAgentEnvironment?,
) {
    /**
     * The environment a program's calls go through: the agent's, bound to a context whose execution path is this
     * call's, one step down, so that their events and spans sit below the call's. [context]'s environment if the
     * agent's unbound one is unknown.
     */
    @OptIn(InternalAgentsApi::class)
    fun programEnvironment(context: AIAgentContext): AIAgentEnvironment {
        val agentEnvironment = environment ?: return context.environment
        val programPath = AgentExecutionInfo(parent = executionInfo, partName = eventId)
        return ContextualAgentEnvironment(agentEnvironment, ProgramCallContext(context, programPath))
    }

    companion object {
        /** The [ToolCallMetadata] key of a code-mode call's [CodeModeCall]. */
        const val KEY: String = "koog.codemode.call"

        /** The [CodeModeCall] in [metadata], if a feature provided one. */
        fun of(metadata: ToolCallMetadata): CodeModeCall? = metadata[KEY] as? CodeModeCall
    }
}

/**
 * [agent]'s context, with the execution path of a program's calls: Koog's environment reports a call's events with its
 * context's path. The rest is [agent]'s own, so state, storage and the LLM session stay shared.
 */
@OptIn(InternalAgentsApi::class)
private class ProgramCallContext(
    private val agent: AIAgentContext,
    override var executionInfo: AgentExecutionInfo,
) : AIAgentContext by agent {
    override val parentContext: AIAgentContext get() = agent
}

/**
 * [environment], also handing each tool call's metadata to the tool in the coroutine context, as [ForwardedMetadata]:
 * an environment made by a feature installed before this one may drop it, as Koog's testing feature does, and a
 * [CodeModeTool] needs the agent's context it holds.
 */
private class MetadataForwardingEnvironment(
    private val environment: AIAgentEnvironment,
) : AIAgentEnvironment {
    override suspend fun executeTool(toolCall: MessagePart.Tool.Call): ReceivedToolResult =
        environment.executeTool(toolCall)

    override suspend fun executeTool(
        toolCall: MessagePart.Tool.Call,
        metadata: ToolCallMetadata,
    ): ReceivedToolResult = withContext(ForwardedMetadata(metadata)) { environment.executeTool(toolCall, metadata) }

    override suspend fun reportProblem(exception: Throwable) = environment.reportProblem(exception)
}

/** The metadata of the tool call running in this coroutine, as [MetadataForwardingEnvironment] received it. */
internal class ForwardedMetadata(
    val metadata: ToolCallMetadata,
) : AbstractCoroutineContextElement(ForwardedMetadata) {
    companion object Key : CoroutineContext.Key<ForwardedMetadata>
}

/**
 * Gives every call of a [CodeModeTool] its [CodeModeCall] in its metadata, on behalf of [feature]: [CodeModeTracing]
 * and [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode] both do, and the same metadata from both
 * does no harm.
 */
internal fun identifyCodeModeCalls(
    feature: AIAgentFeature<*, *>,
    pipeline: AIAgentGraphPipeline,
) {
    // Koog makes the environment once per agent run, the same way each time.
    val environment = AtomicReference<AIAgentEnvironment?>()
    pipeline.interceptEnvironmentCreated(feature) { _, made ->
        MetadataForwardingEnvironment(made).also(environment::set)
    }
    pipeline.provideToolCallMetadata(feature) { event ->
        val tool =
            event.context.llm.toolRegistry
                .getToolOrNull(event.toolName)
        if (tool is CodeModeTool) {
            mapOf(
                CodeModeCall.KEY to
                    CodeModeCall(event.toolCallId, event.eventId, event.executionInfo, environment.get()),
            )
        } else {
            emptyMap()
        }
    }
}
