package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.entity.AIAgentStorageKey
import ai.koog.agents.core.annotation.ExperimentalAgentsApi
import ai.koog.agents.core.feature.AIAgentFeature
import ai.koog.agents.core.feature.debugger.Debugger
import ai.koog.agents.core.feature.handler.AgentLifecycleEventType
import ai.koog.agents.core.feature.pipeline.AIAgentGraphPipeline
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * The features installed in an agent's pipeline, in install order, and which of them intercept the creation of the
 * agent's environment. A feature installed twice keeps the place of its first install, as its handlers do.
 *
 * Koog 1.4.0 keeps both private: a feature can look another one up, but not list the features installed after it. So
 * [of] reads them from the pipeline's fields by reflection. A Koog release that renames those fields makes [of] return
 * `null`, and the order checks are skipped with a warning; this library's tests of the checks catch that on upgrade.
 *
 * @property installed the installed features' keys, in install order.
 * @property environmentTransformers the keys of the features that intercept the environment's creation, and may
 *   replace it.
 */
internal class FeatureOrder private constructor(
    val installed: List<AIAgentStorageKey<*>>,
    val environmentTransformers: Set<AIAgentStorageKey<*>>,
) {
    /**
     * The features installed after [feature], except Koog's debugger: Koog installs it itself, after every other
     * feature, when the `KOOG_FEATURES` setting asks for it.
     */
    @OptIn(ExperimentalAgentsApi::class)
    fun installedAfter(feature: AIAgentFeature<*, *>): List<AIAgentStorageKey<*>> =
        installed
            .dropWhile { it != feature.key }
            .drop(1)
            .filterNot { it == Debugger.key }

    /**
     * The features installed after [feature] that intercept the environment's creation, except [observers], which
     * only look at the environment.
     */
    fun environmentTransformersAfter(
        feature: AIAgentFeature<*, *>,
        observers: Set<AIAgentStorageKey<*>>,
    ): List<AIAgentStorageKey<*>> = installedAfter(feature).filter { it in environmentTransformers && it !in observers }

    companion object {
        /** [pipeline]'s features, or `null` if Koog's pipeline no longer keeps them where this looks. */
        fun of(pipeline: AIAgentGraphPipeline): FeatureOrder? =
            runCatching {
                val base = pipeline.field("basePipelineDelegate")
                val installed = (base.field("registeredFeatures") as Map<*, *>).keys
                val handlers =
                    base.field("agentLifecycleHandlersCollector").field("featureToHandlersMap") as Map<*, *>
                val transformers =
                    handlers
                        .filterValues { featureHandlers ->
                            val byEvent = checkNotNull(featureHandlers).field("handlersByEventType") as Map<*, *>
                            byEvent[AgentLifecycleEventType.AgentEnvironmentTransforming]
                                .let { it is Collection<*> && it.isNotEmpty() }
                        }.keys
                FeatureOrder(
                    installed.filterIsInstance<AIAgentStorageKey<*>>(),
                    transformers.filterIsInstance<AIAgentStorageKey<*>>().toSet(),
                )
            }.onFailure { failure ->
                logger.warn(failure) {
                    "Can't read the install order of the agent's features from Koog's pipeline, so the install " +
                        "order of DurableCodeMode and CodeModeTracing is not checked"
                }
            }.getOrNull()

        /** The value of field [name], declared by this object's class or one of its superclasses. */
        private fun Any.field(name: String): Any {
            val field =
                generateSequence<Class<*>>(javaClass) { it.superclass }
                    .firstNotNullOfOrNull { type -> type.declaredFields.firstOrNull { it.name == name } }
                    ?: throw NoSuchFieldException("${javaClass.name}.$name")
            field.isAccessible = true
            return checkNotNull(field.get(this)) { "${javaClass.name}.$name is null" }
        }

        private val logger = KotlinLogging.logger {}
    }
}

/** The names of the features [keys], quoted and comma-separated, for an error message. */
internal fun quotedNames(keys: Collection<AIAgentStorageKey<*>>): String = keys.joinToString { "'${it.name}'" }
