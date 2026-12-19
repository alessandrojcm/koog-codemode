package dev.alessandrojcm.codemode.temporal

import dev.alessandrojcm.codemode.CodeModeSetupException
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.ProgramMismatchException
import dev.alessandrojcm.codemode.durable.ReplayDivergedException
import kotlin.reflect.KClass
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * How a [TemporalSupervisor] runs its sessions. The options travel with a session's workflow input when the session
 * starts, so a session keeps the options it started with: a later `run` that attaches to it, or a worker configured
 * differently, does not change them.
 *
 * Each attempt of a session is one attempt of the session's activity:
 *
 * - The activity heartbeats every [heartbeatInterval] while the agent runs. When Temporal hears no heartbeat for
 *   [heartbeatTimeout], it considers the node dead and schedules the next attempt, on any worker of the task queue.
 *   Temporal's SDK throttles the heartbeats it sends to at most one per 80% of [heartbeatTimeout].
 * - [startToCloseTimeout] bounds one attempt from start to finish, however healthy its node is. It must exceed the
 *   longest agent run you expect.
 * - [retry] decides when a failed attempt is followed by another, and when the session fails instead.
 *
 * A session's workflow id is [workflowIdPrefix] followed by its session id.
 *
 * The defaults suit agent sessions of up to an hour: a 10-second heartbeat interval, a 30-second heartbeat timeout and
 * a one-hour start-to-close timeout, with [SessionRetryPolicy]'s defaults.
 *
 * @throws IllegalArgumentException if a duration is not positive and finite, or [heartbeatInterval] is not shorter
 *   than [heartbeatTimeout].
 */
public class TemporalSupervisorOptions(
    public val heartbeatInterval: Duration = 10.seconds,
    public val heartbeatTimeout: Duration = 30.seconds,
    public val startToCloseTimeout: Duration = 1.hours,
    public val retry: SessionRetryPolicy = SessionRetryPolicy(),
    public val workflowIdPrefix: String = "koog-codemode-session:",
) {
    init {
        requirePositive("heartbeatInterval", heartbeatInterval)
        requirePositive("heartbeatTimeout", heartbeatTimeout)
        requirePositive("startToCloseTimeout", startToCloseTimeout)
        require(heartbeatInterval < heartbeatTimeout) {
            "heartbeatInterval ($heartbeatInterval) must be shorter than heartbeatTimeout ($heartbeatTimeout)"
        }
    }

    internal fun policy(): SessionPolicy =
        SessionPolicy(
            heartbeatIntervalMillis = heartbeatInterval.inWholeMilliseconds,
            heartbeatTimeoutMillis = heartbeatTimeout.inWholeMilliseconds,
            startToCloseTimeoutMillis = startToCloseTimeout.inWholeMilliseconds,
            maxAttempts = retry.maxAttempts,
            initialRetryIntervalMillis = retry.initialInterval.inWholeMilliseconds,
            backoffCoefficient = retry.backoffCoefficient,
            maximumRetryIntervalMillis = retry.maximumInterval.inWholeMilliseconds,
            nonRetryable = retry.nonRetryableClassNames(),
        )
}

/**
 * When a [TemporalSupervisor] runs a failed session again. An attempt fails when the agent throws, or when Temporal
 * times it out (its node stopped heartbeating, or it ran past the start-to-close timeout).
 *
 * - A failed attempt is followed by the next after [initialInterval], growing by [backoffCoefficient] per attempt up
 *   to [maximumInterval], until [maxAttempts] attempts have run. Then the session fails.
 * - A failure whose exception, or any exception in its cause chain, is an instance of one of [nonRetryableExceptions]
 *   (matched by class name, superclasses included) ends the session at once. The library's durable and setup failures
 *   are always non-retryable, whatever this set holds: [FencedOutException], [ProgramMismatchException],
 *   [ReplayDivergedException] and [CodeModeSetupException], which includes
 *   [DurableCodeModeSetupException][dev.alessandrojcm.codemode.durable.DurableCodeModeSetupException]. Retrying them
 *   cannot succeed: they mean a later attempt owns the session, the program or its journal no longer match, or the
 *   agent is wired so that no attempt can recover its program runs or code mode would misbehave.
 *
 * The defaults: 10 attempts, waiting 1 second after the first failure and doubling up to 1 minute.
 *
 * @throws IllegalArgumentException if [maxAttempts] is less than 1, an interval is not positive and finite,
 *   [backoffCoefficient] is less than 1, or [maximumInterval] is shorter than [initialInterval].
 */
public class SessionRetryPolicy(
    public val maxAttempts: Int = 10,
    public val initialInterval: Duration = 1.seconds,
    public val backoffCoefficient: Double = 2.0,
    public val maximumInterval: Duration = 1.minutes,
    public val nonRetryableExceptions: Set<KClass<out Throwable>> = emptySet(),
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, was $maxAttempts" }
        requirePositive("initialInterval", initialInterval)
        requirePositive("maximumInterval", maximumInterval)
        require(backoffCoefficient >= 1.0) { "backoffCoefficient must be at least 1, was $backoffCoefficient" }
        require(maximumInterval >= initialInterval) {
            "maximumInterval ($maximumInterval) must not be shorter than initialInterval ($initialInterval)"
        }
    }

    internal fun nonRetryableClassNames(): List<String> =
        (DURABLE_FAILURES + nonRetryableExceptions).map { it.java.name }.distinct().sorted()

    private companion object {
        val DURABLE_FAILURES: Set<KClass<out Throwable>> =
            setOf(
                FencedOutException::class,
                ProgramMismatchException::class,
                ReplayDivergedException::class,
                CodeModeSetupException::class,
            )
    }
}

private fun requirePositive(
    name: String,
    duration: Duration,
) {
    require(duration.isPositive() && duration.isFinite()) { "$name must be positive and finite, was $duration" }
}
