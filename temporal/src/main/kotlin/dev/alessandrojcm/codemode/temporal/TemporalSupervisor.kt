package dev.alessandrojcm.codemode.temporal

import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import dev.alessandrojcm.codemode.supervision.Supervisor
import io.temporal.api.enums.v1.WorkflowIdConflictPolicy
import io.temporal.api.enums.v1.WorkflowIdReusePolicy
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowExecutionAlreadyStarted
import io.temporal.client.WorkflowFailedException
import io.temporal.client.WorkflowOptions
import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext

/**
 * A [Supervisor] that runs each **supervisor** session as a Temporal workflow on [taskQueue], so that any worker
 * polling that queue can take a session over when the node running it dies (ADR 0002). Workers run sessions once
 * [registerSupervisedAgents] has registered the agents on them.
 *
 * Shape: a session is one workflow, with id [TemporalSupervisorOptions.workflowIdPrefix] followed by the session id.
 * The workflow schedules one activity and returns its output. Each attempt of the session is an attempt of that
 * activity: it runs the agent with `Attempt(sessionId, n, epoch = n)` in its coroutine context, where `n` is
 * Temporal's activity attempt number, and heartbeats while the agent runs. When the node dies its heartbeats stop,
 * Temporal times the attempt out after the heartbeat timeout and retries the activity, on any worker, with the next
 * attempt number.
 *
 * Invariants:
 * - Attempt numbers only increase, so each attempt's **epoch** is greater than every earlier attempt's, and durable
 *   program runs fence out the attempts before it. Temporal numbers an activity's attempts 1, 2, 3, …; the workflow
 *   schedules exactly one activity and never retries itself or continues as new; and a session id is never reused: a
 *   session that completed or failed stays that way (Temporal's `REJECT_DUPLICATE` reuse policy), because a new
 *   workflow would number its attempts from 1 again. Resetting a session's workflow from Temporal's UI or CLI breaks
 *   this, and is not supported. Temporal forgets a closed workflow after the namespace's retention period; a [run]
 *   with its session id after that starts a new workflow at attempt 1, which a journal kept from the earlier attempts
 *   fences out. To run a session again, give it a new session id.
 * - [run] for a session that is running attaches to its workflow (the `USE_EXISTING` conflict policy), and for one that
 *   has closed returns its outcome, so a session's agent never runs as two concurrent sessions. An attaching [run]
 *   ignores its own input and options: the session keeps those it started with. Use the same agent for a session
 *   every time; the output is read with the serializer of the agent passed to [run].
 * - The agent's input and output cross the wire as JSON, written and read with the agent's serializers.
 *
 * Errors: [run] throws [SupervisedSessionFailedException] when the session's workflow failed: retries ran out, an
 * attempt failed with a non-retryable exception (see [SessionRetryPolicy.nonRetryableExceptions]), or the
 * workflow was cancelled or terminated from outside. Its `attempts` is the number of attempts that ran, or 0 when the
 * workflow ended without an attempt reporting one; its `cause` is the last attempt's failure as Temporal reports it:
 * an [ApplicationFailure] whose `type` is the agent's exception class name, a `TimeoutFailure`, or for a workflow
 * ended from outside, Temporal's failure. Errors from Temporal's client, such as an unreachable server, propagate as
 * Temporal's exceptions.
 *
 * Cancellation: cancelling [run]'s caller stops waiting for the output but leaves the session running; a later [run]
 * for the session attaches to it. [run] waits without holding a thread, except for the short blocking call that
 * starts the workflow, which runs on [blockingDispatcher].
 */
public class TemporalSupervisor(
    private val client: WorkflowClient,
    private val taskQueue: String,
    private val options: TemporalSupervisorOptions = TemporalSupervisorOptions(),
    private val blockingDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Supervisor {
    override suspend fun <I, O> run(
        agent: SupervisedAgent<I, O>,
        sessionId: String,
        input: I,
    ): O {
        val workflowId = options.workflowIdPrefix + sessionId
        val request =
            SessionRequest(
                agent = agent.name,
                sessionId = sessionId,
                input = wireJson.encodeToJsonElement(agent.input, input),
                policy = options.policy(),
            )
        withContext(blockingDispatcher) {
            start(workflowId, wireJson.encodeToString(request))
        }
        val output =
            try {
                client.newUntypedWorkflowStub(workflowId).getResultAsync(String::class.java).await()
            } catch (failed: WorkflowFailedException) {
                throw sessionFailed(sessionId, failed)
            }
        return wireJson.decodeFromString(agent.output, output)
    }

    /** Starts the session's workflow, or leaves the one already running or closed under [workflowId] alone. */
    private fun start(
        workflowId: String,
        request: String,
    ) {
        val workflowOptions =
            WorkflowOptions
                .newBuilder()
                .setWorkflowId(workflowId)
                .setTaskQueue(taskQueue)
                .setWorkflowIdConflictPolicy(WorkflowIdConflictPolicy.WORKFLOW_ID_CONFLICT_POLICY_USE_EXISTING)
                .setWorkflowIdReusePolicy(WorkflowIdReusePolicy.WORKFLOW_ID_REUSE_POLICY_REJECT_DUPLICATE)
                .build()
        try {
            client.newUntypedWorkflowStub(WORKFLOW_TYPE, workflowOptions).start(request)
        } catch (expectedOnceClosed: WorkflowExecutionAlreadyStarted) {
            // The session has closed. Its outcome is read by workflow id, as a running session's is.
        }
    }

    private fun sessionFailed(
        sessionId: String,
        failed: WorkflowFailedException,
    ): SupervisedSessionFailedException {
        val sessionFailure = (failed.cause as? ApplicationFailure)?.takeIf { it.type == SESSION_FAILED_TYPE }
        val lastAttemptFailure = (sessionFailure?.cause as? ActivityFailure)?.cause
        return SupervisedSessionFailedException(
            sessionId = sessionId,
            attempts = firstLong(sessionFailure?.details)?.toInt() ?: 0,
            cause = lastAttemptFailure ?: failed.cause ?: failed,
        )
    }
}
