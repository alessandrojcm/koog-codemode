package dev.alessandrojcm.codemode.temporal

import io.temporal.common.converter.Values
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** The workflow type of a supervised session, as Temporal's UI and CLI show it. */
internal const val WORKFLOW_TYPE: String = "KoogSupervisedSession"

/** The activity type that runs one attempt of a supervised session. */
internal const val ACTIVITY_TYPE: String = "KoogRunSupervisedAgent"

/** The [io.temporal.failure.ApplicationFailure] type a session's workflow fails with once it gives up. */
internal const val SESSION_FAILED_TYPE: String = "KoogSupervisedSessionFailed"

/** The failure type of an attempt that reached a worker with no agent registered under the session's agent name. */
internal const val UNKNOWN_AGENT_TYPE: String = "KoogUnknownSupervisedAgent"

/** The failure type of an attempt whose worker thread was interrupted, for example by `WorkerFactory.shutdownNow`. */
internal const val INTERRUPTED_TYPE: String = "KoogSupervisedAttemptInterrupted"

/** JSON for everything this module puts on the wire: workflow input, activity input and output. */
internal val wireJson: Json = Json { ignoreUnknownKeys = true }

/**
 * A session as its workflow receives it, and as its activity receives it again: the agent's name, the session id, the
 * agent's input as JSON (written with the agent's input serializer) and how to run it.
 */
@Serializable
internal data class SessionRequest(
    val agent: String,
    val sessionId: String,
    val input: JsonElement,
    val policy: SessionPolicy,
)

/** [TemporalSupervisorOptions] as they travel with a session. */
@Serializable
internal data class SessionPolicy(
    val heartbeatIntervalMillis: Long,
    val heartbeatTimeoutMillis: Long,
    val startToCloseTimeoutMillis: Long,
    val maxAttempts: Int,
    val initialRetryIntervalMillis: Long,
    val backoffCoefficient: Double,
    val maximumRetryIntervalMillis: Long,
    val nonRetryable: List<String>,
)

/** The first value in [values] as a [Long], or `null` if there is none or it is not a number. */
internal fun firstLong(values: Values?): Long? =
    if (values == null || values.size == 0) {
        null
    } else {
        runCatching { values.get(0, Long::class.javaObjectType) }.getOrNull()
    }
