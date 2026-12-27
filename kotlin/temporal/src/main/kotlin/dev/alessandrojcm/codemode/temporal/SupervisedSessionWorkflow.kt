package dev.alessandrojcm.codemode.temporal

import io.temporal.activity.ActivityOptions
import io.temporal.api.enums.v1.RetryState
import io.temporal.common.RetryOptions
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.TimeoutFailure
import io.temporal.workflow.Workflow
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import java.time.Duration

/**
 * One supervised session. Its input and output are JSON text: a [SessionRequest], and the agent's output written with
 * the agent's output serializer.
 */
@WorkflowInterface
internal interface SupervisedSessionWorkflow {
    @WorkflowMethod(name = WORKFLOW_TYPE)
    fun run(request: String): String
}

/**
 * Schedules exactly one activity, [SupervisedAgentActivity], and returns its output. Temporal retries that activity on
 * failure and on heartbeat timeout, so each attempt of the session is an attempt of the same activity and its attempt
 * number only grows. The workflow never schedules a second activity, retries itself or continues as new: any of those
 * would start attempt numbers at 1 again.
 *
 * When the activity fails for good, the workflow fails with a non-retryable [ApplicationFailure] of type
 * [SESSION_FAILED_TYPE] whose first detail is the number of attempts, and whose cause is the [ActivityFailure].
 */
internal class SupervisedSessionWorkflowImpl : SupervisedSessionWorkflow {
    override fun run(request: String): String {
        val session = wireJson.decodeFromString<SessionRequest>(request)
        val activity = Workflow.newActivityStub(SupervisedAgentActivity::class.java, activityOptions(session.policy))
        return try {
            activity.run(request)
        } catch (failure: ActivityFailure) {
            val attempts = attempts(failure, session.policy)
            throw ApplicationFailure.newNonRetryableFailureWithCause(
                "Supervised session ${session.sessionId} failed after $attempts attempts",
                SESSION_FAILED_TYPE,
                failure,
                attempts,
            )
        }
    }

    private fun activityOptions(policy: SessionPolicy): ActivityOptions =
        ActivityOptions
            .newBuilder()
            .setStartToCloseTimeout(Duration.ofMillis(policy.startToCloseTimeoutMillis))
            .setHeartbeatTimeout(Duration.ofMillis(policy.heartbeatTimeoutMillis))
            .setRetryOptions(
                RetryOptions
                    .newBuilder()
                    .setMaximumAttempts(policy.maxAttempts)
                    .setInitialInterval(Duration.ofMillis(policy.initialRetryIntervalMillis))
                    .setBackoffCoefficient(policy.backoffCoefficient)
                    .setMaximumInterval(Duration.ofMillis(policy.maximumRetryIntervalMillis))
                    .build(),
            ).build()

    /**
     * How many attempts ran before [failure]: all of them when the retries ran out; otherwise the attempt number the
     * last attempt recorded, in its failure's details or its last heartbeat; 0 if neither is known.
     */
    private fun attempts(
        failure: ActivityFailure,
        policy: SessionPolicy,
    ): Long {
        if (failure.retryState == RetryState.RETRY_STATE_MAXIMUM_ATTEMPTS_REACHED) {
            return policy.maxAttempts.toLong()
        }
        val recorded =
            when (val cause = failure.cause) {
                is ApplicationFailure -> firstLong(cause.details)
                is TimeoutFailure -> firstLong(cause.lastHeartbeatDetails)
                else -> null
            }
        return recorded ?: 0
    }
}
