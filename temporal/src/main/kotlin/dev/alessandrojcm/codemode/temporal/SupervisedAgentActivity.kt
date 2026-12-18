package dev.alessandrojcm.codemode.temporal

import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import io.temporal.activity.Activity
import io.temporal.activity.ActivityExecutionContext
import io.temporal.activity.ActivityInterface
import io.temporal.activity.ActivityMethod
import io.temporal.client.ActivityCompletionException
import io.temporal.failure.ApplicationFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.future.future
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One attempt of a supervised session: runs the session's agent and returns its output as JSON text. */
@ActivityInterface
internal interface SupervisedAgentActivity {
    @ActivityMethod(name = ACTIVITY_TYPE)
    fun run(request: String): String
}

/**
 * Runs the agent named in a [SessionRequest] in a coroutine on [dispatcher], with the attempt's [Attempt] in its
 * context, while the activity thread heartbeats. The attempt's number is also its epoch.
 *
 * The attempt number is Temporal's activity attempt number. The activity thread waits for the agent in slices of the
 * heartbeat interval and heartbeats between them, with the attempt number as the heartbeat's details. When a heartbeat
 * reports that Temporal cancelled the attempt, timed it out or is shutting the worker down, the agent's coroutine is
 * cancelled and the activity ends with Temporal's exception.
 *
 * The agent's failures become [ApplicationFailure]s typed with the exception's class name and carrying the attempt
 * number as their only detail; they are non-retryable when the exception or one in its cause chain is an instance of
 * a class named in the session's non-retryable list.
 */
internal class SupervisedAgentActivityImpl(
    private val agents: Map<String, SupervisedAgent<*, *>>,
    private val dispatcher: CoroutineDispatcher,
) : SupervisedAgentActivity {
    override fun run(request: String): String {
        val context = Activity.getExecutionContext()
        val session = wireJson.decodeFromString<SessionRequest>(request)
        val number = context.info.attempt
        // Two attempts can run at once (a node Temporal believes dead may still run), so epochs must increase.
        val attempt = Attempt(session.sessionId, number, epoch = number.toLong())
        val agent =
            agents[session.agent] ?: throw ApplicationFailure
                .newBuilder()
                .setMessage("No supervised agent named ${session.agent} is registered on this worker")
                .setType(UNKNOWN_AGENT_TYPE)
                .setDetails(attempt.number.toLong())
                .build()
        val job = Job()
        val output =
            CoroutineScope(dispatcher + job + attempt + CoroutineName("supervised session ${session.sessionId}"))
                .future { agent.runJson(session.input, session.sessionId) }
        return awaitHeartbeating(context, output, job, attempt, session.policy)
    }

    private fun awaitHeartbeating(
        context: ActivityExecutionContext,
        output: CompletableFuture<String>,
        job: Job,
        attempt: Attempt,
        policy: SessionPolicy,
    ): String {
        var result: String? = null
        while (result == null) {
            heartbeat(context, job, attempt)
            result = awaitSlice(output, job, attempt, policy)
        }
        return result
    }

    /** Heartbeats; if Temporal has ended this attempt, cancels the agent and rethrows Temporal's exception. */
    private fun heartbeat(
        context: ActivityExecutionContext,
        job: Job,
        attempt: Attempt,
    ) {
        try {
            context.heartbeat(attempt.number.toLong())
        } catch (ended: ActivityCompletionException) {
            job.cancel(CancellationException("Temporal ended attempt ${attempt.number}", ended))
            throw ended
        }
    }

    /** The agent's output if it finishes within one heartbeat interval, otherwise `null`. */
    private fun awaitSlice(
        output: CompletableFuture<String>,
        job: Job,
        attempt: Attempt,
        policy: SessionPolicy,
    ): String? =
        try {
            output.get(policy.heartbeatIntervalMillis, TimeUnit.MILLISECONDS)
        } catch (expected: TimeoutException) {
            null
        } catch (failed: ExecutionException) {
            throw agentFailure(failed.cause ?: failed, attempt, policy)
        } catch (cancelled: CancellationException) {
            throw agentFailure(cancelled, attempt, policy)
        } catch (interrupted: InterruptedException) {
            job.cancel(CancellationException("Attempt ${attempt.number} was interrupted", interrupted))
            Thread.currentThread().interrupt()
            throw ApplicationFailure
                .newBuilder()
                .setMessage("Attempt ${attempt.number} of session ${attempt.sessionId} was interrupted")
                .setType(INTERRUPTED_TYPE)
                .setCause(interrupted)
                .setDetails(attempt.number.toLong())
                .build()
        }

    private fun agentFailure(
        error: Throwable,
        attempt: Attempt,
        policy: SessionPolicy,
    ): ApplicationFailure =
        ApplicationFailure
            .newBuilder()
            .setMessage(error.message ?: error.javaClass.name)
            .setType(error.javaClass.name)
            .setCause(error)
            .setDetails(attempt.number.toLong())
            .setNonRetryable(isNonRetryable(error, policy.nonRetryable.toSet()))
            .build()

    private fun isNonRetryable(
        error: Throwable,
        names: Set<String>,
    ): Boolean =
        generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSE_DEPTH)
            .any { cause -> generateSequence<Class<*>>(cause.javaClass) { it.superclass }.any { it.name in names } }

    private companion object {
        /** Bounds the walk down a cause chain, which may loop. */
        const val MAX_CAUSE_DEPTH = 32
    }
}

private suspend fun <I, O> SupervisedAgent<I, O>.runJson(
    input: JsonElement,
    sessionId: String,
): String = wireJson.encodeToString(output, run(wireJson.decodeFromJsonElement(this.input, input), sessionId))
