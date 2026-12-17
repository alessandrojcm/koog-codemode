package dev.alessandrojcm.codemode.temporal

import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import io.temporal.worker.Worker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Makes [worker] run the sessions of [agents]: registers the supervised session workflow and the activity that runs
 * one attempt of a session. Call it once per worker, with every agent the worker should run, before starting the
 * worker's factory. Every worker polling the task queue a [TemporalSupervisor] uses must register the same agents
 * under the same names, because Temporal sends each attempt to whichever worker polls first.
 *
 * An attempt runs its agent in a coroutine on [dispatcher], with the attempt's [Attempt] in its coroutine context,
 * while the activity's thread heartbeats every `heartbeatInterval` of the session's [TemporalSupervisorOptions].
 * Heartbeats therefore show that the node is alive, not that the agent is making progress. When Temporal cancels the
 * attempt, times it out, or the worker shuts down, the next heartbeat cancels the agent's coroutine. A node that loses
 * its connection to Temporal also cancels its agent, once Temporal's SDK has gone a heartbeat timeout without
 * delivering a heartbeat.
 *
 * An attempt that reaches a worker with no agent registered under the session's agent name fails and is retried,
 * possibly on another worker, so a rolling deploy that adds an agent does not end its sessions.
 *
 * @throws IllegalArgumentException if two of [agents] share a name.
 * @throws IllegalStateException from Temporal if the workflow or activity is already registered on [worker], or its
 *   factory has started.
 */
public fun registerSupervisedAgents(
    worker: Worker,
    agents: Collection<SupervisedAgent<*, *>>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val byName = agents.associateBy { it.name }
    require(byName.size == agents.size) {
        "Supervised agent names must be unique, got ${agents.map { it.name }}"
    }
    worker.registerWorkflowImplementationTypes(SupervisedSessionWorkflowImpl::class.java)
    worker.registerActivitiesImplementations(SupervisedAgentActivityImpl(byName, dispatcher))
}
