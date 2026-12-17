package dev.alessandrojcm.codemode.supervision

import kotlinx.serialization.KSerializer
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Runs agent sessions to completion across crashes: when the node running a session dies, the supervisor runs it
 * again, on this node or another, with a higher [Attempt] number. With Koog's `Persistence` and
 * [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode] installed, the new attempt resumes the agent
 * graph from its last checkpoint and replays any program run that was in progress from its journal.
 *
 * Implementations: [LocalSupervisor] retries in this process; `TemporalSupervisor` (module `koog-codemode-temporal`)
 * runs each session as a Temporal workflow, so any worker node can take it over. `SupervisorContract` in this
 * library's test fixtures checks an implementation against this contract.
 *
 * Invariants:
 * - At most one attempt of a session is current. Attempt numbers only increase, and each attempt runs with its
 *   [Attempt] in its coroutine context. Durable program runs acquire their journals with its [Attempt.epoch], so each
 *   attempt fences out every earlier one: a distributed supervisor gives increasing epochs, and one that runs attempts
 *   one after another in a single process gives `null`, each journal's next epoch.
 * - [run] for a session that is already running or has completed attaches to it: it returns the same output and never
 *   starts a second copy.
 *
 * Errors: [run] throws [SupervisedSessionFailedException] once the supervisor gives up on a session (its retries are
 * exhausted, or the failure is not retryable); cancelling [run]'s caller stops waiting but does not cancel the session.
 */
public interface Supervisor {
    /**
     * Runs [agent] on [input] as session [sessionId] and returns its output, running it again after crashes until it
     * completes or the supervisor gives up.
     */
    public suspend fun <I, O> run(
        agent: SupervisedAgent<I, O>,
        sessionId: String,
        input: I,
    ): O
}

/**
 * An agent a [Supervisor] can run on any node. Register the same agent, under the same [name], on every node that may
 * run its sessions: a distributed supervisor sends a session to a node by name, with its input serialized by [input].
 *
 * [run] must start the agent with `sessionId` as Koog's session id (`agent.run(input, sessionId)`), so that a later
 * attempt restores the same session.
 */
public class SupervisedAgent<I, O>(
    public val name: String,
    public val input: KSerializer<I>,
    public val output: KSerializer<O>,
    public val run: suspend (input: I, sessionId: String) -> O,
)

/**
 * The attempt of a supervised session running in this coroutine context.
 *
 * @property sessionId the session.
 * @property number the attempt's number: 1 for the first, increasing with each attempt the supervisor runs.
 * @property epoch the epoch the session's durable program runs acquire their journals with, or `null` for each
 *   journal's next epoch. A supervisor that can run two attempts of one session at once, on different nodes (a node it
 *   believes dead may still be running), must give increasing epochs, so the later attempt fences out the earlier one
 *   whatever order they reach the journal in. A supervisor that runs a session's attempts strictly one after another
 *   in one process passes `null`: each attempt then takes over from the last, including attempts of an earlier
 *   process whose journals are in a shared store. With `null`, the last attempt to acquire a journal owns it: two
 *   attempts still never both write to it, but an earlier attempt that reaches the journal late takes it over from a
 *   later one instead of being refused, which only a supervisor without overlapping attempts can rule out.
 */
public data class Attempt(
    val sessionId: String,
    val number: Long,
    val epoch: Long?,
) : AbstractCoroutineContextElement(Attempt) {
    /** The key of [Attempt] in a coroutine context. */
    public companion object Key : CoroutineContext.Key<Attempt>
}

/** The supervisor gave up on session [sessionId] after [attempts] attempts; [cause] is the last attempt's failure. */
public class SupervisedSessionFailedException(
    public val sessionId: String,
    public val attempts: Long,
    cause: Throwable?,
) : IllegalStateException("Supervised session $sessionId failed after $attempts attempts", cause)
