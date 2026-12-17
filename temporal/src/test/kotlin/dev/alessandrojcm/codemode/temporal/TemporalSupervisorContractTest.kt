package dev.alessandrojcm.codemode.temporal

import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.codemode.supervision.Supervisor
import dev.alessandrojcm.codemode.supervision.SupervisorContract
import io.temporal.failure.ApplicationFailure
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.WorkerFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Checks [TemporalSupervisor] against the [Supervisor] contract, on Temporal's in-process test server in real time,
 * with one worker running the contract's agents and 50-millisecond retry intervals.
 */
class TemporalSupervisorContractTest : SupervisorContract() {
    private val environment =
        TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder().setUseTimeskipping(false).build())
    private val factory = WorkerFactory.newInstance(environment.workflowClient)

    override suspend fun supervisor(
        agents: List<SupervisedAgent<*, *>>,
        maxAttempts: Int,
    ): Supervisor {
        registerSupervisedAgents(factory.newWorker(TASK_QUEUE), agents)
        factory.start()
        val options =
            TemporalSupervisorOptions(
                heartbeatInterval = 100.milliseconds,
                heartbeatTimeout = 1.seconds,
                startToCloseTimeout = 30.seconds,
                retry = SessionRetryPolicy(maxAttempts, 50.milliseconds, 1.0, 50.milliseconds),
            )
        return TemporalSupervisor(environment.workflowClient, TASK_QUEUE, options)
    }

    override fun closeSupervisor() {
        factory.shutdownNow()
        environment.close()
    }

    /** Temporal reports an agent's exception as an [ApplicationFailure] typed with the exception's class name. */
    override fun exceptionType(failure: Throwable): String =
        (failure as? ApplicationFailure)?.type ?: failure.javaClass.name

    private companion object {
        const val TASK_QUEUE = "supervisor-contract"
    }
}
