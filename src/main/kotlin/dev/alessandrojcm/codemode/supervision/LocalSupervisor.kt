package dev.alessandrojcm.codemode.supervision

import dev.alessandrojcm.codemode.CodeModeSetupException
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.ProgramMismatchException
import dev.alessandrojcm.codemode.durable.ReplayDivergedException
import dev.alessandrojcm.codemode.outcomeOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlin.coroutines.cancellation.CancellationException

/**
 * A [Supervisor] in this process: it runs each session's attempts one after another in [scope], retrying a failed
 * attempt until one completes or it gives up. It notices failures the agent run throws (an attempt's exception), not a
 * process dying; for that, use a distributed supervisor such as `TemporalSupervisor`.
 *
 * Attempts of a session are numbered from 1, and each runs with its [Attempt] in its coroutine context. The numbers
 * keep increasing across [run] calls for the same session for the life of this supervisor, and start again at 1 in a
 * new one. Their [Attempt.epoch] is `null`: since this supervisor runs a session's attempts one after another, each
 * durable program run takes its journal's next epoch, which fences out every earlier attempt. So a new supervisor, in
 * this process or another, resumes a session an earlier one left half-done, as long as both share the journal store
 * and `Persistence`'s storage.
 *
 * After a failed attempt, the next starts at once if fewer than [maxAttempts] attempts have run and [retryOn] accepts
 * the failure; otherwise the supervisor gives up and [run] throws [SupervisedSessionFailedException] with that failure
 * as its cause. An attempt cancelled from inside (its agent run threw [CancellationException]) is a failure like any
 * other, and so is one whose output [SupervisedAgent.output] can't encode. An exception [retryOn] throws ends the
 * session, and [run] throws it. No failure of a session reaches [scope], so it leaves the other sessions running.
 *
 * A session is running from the first [run] call for it until it completes or the supervisor gives up. Concurrent
 * [run] calls for a running session attach to it, whatever input they pass, and get its output or failure. A
 * completed session's output stays in memory, encoded with its agent's [SupervisedAgent.output], and later [run] calls
 * return it decoded, without running the agent. A session the supervisor gave up on is forgotten, apart from its
 * attempt numbers: a later [run] starts it again, and its program runs resume from their journals, which the
 * supervisor leaves as they are. [DurableRuns][dev.alessandrojcm.codemode.durable.DurableRuns] inspects, abandons and
 * deletes them. A session id belongs to one agent: [run] with another agent's
 * [SupervisedAgent.name] throws [IllegalArgumentException].
 *
 * Cancelling a [run] caller stops it waiting; the session keeps running in [scope]. Cancelling [scope] cancels every
 * session, and [run] callers waiting for them get [CancellationException].
 *
 * @param maxAttempts how many attempts a session gets per [run] that starts it, at least 1.
 * @param retryOn whether a failed attempt is worth retrying; by default, any failure but a fenced-out, mismatched or
 *   diverged program run, or durable code mode wired wrong (see [isRetryable]).
 * @param scope where sessions run; by default, a scope of this supervisor's own on [Dispatchers.Default].
 */
public class LocalSupervisor(
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val retryOn: (Throwable) -> Boolean = ::isRetryable,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : Supervisor {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be at least 1, was $maxAttempts" }
    }

    private class Session(
        val agentName: String,
        val outputJson: CompletableDeferred<String>,
    )

    private val lock = Any()
    private val sessions = mutableMapOf<String, Session>()
    private val lastAttempts = mutableMapOf<String, Int>()

    override suspend fun <I, O> run(
        agent: SupervisedAgent<I, O>,
        sessionId: String,
        input: I,
    ): O {
        val session =
            synchronized(lock) {
                sessions[sessionId]?.also {
                    require(it.agentName == agent.name) {
                        "Session $sessionId belongs to agent ${it.agentName}, not ${agent.name}"
                    }
                } ?: start(agent, sessionId, input)
            }
        return Json.decodeFromString(agent.output, session.outputJson.await())
    }

    /** Starts [sessionId]'s attempts in [scope]. Called holding [lock]. */
    private fun <I, O> start(
        agent: SupervisedAgent<I, O>,
        sessionId: String,
        input: I,
    ): Session {
        val session = Session(agent.name, CompletableDeferred())
        sessions[sessionId] = session
        val running =
            scope.launch {
                // Any failure, such as one retryOn throws, is this session's: in scope it could cancel the others.
                val failure = outcomeOf { attempts(agent, sessionId, input, session) }.fold({ it }, { it })
                if (failure != null) {
                    synchronized(lock) { sessions.remove(sessionId) }
                    val _ = session.outputJson.completeExceptionally(failure)
                }
            }
        // A session cancelled with its scope leaves no waiter hanging, and can be started again.
        val _ =
            running.invokeOnCompletion { cause ->
                if (cause != null && session.outputJson.completeExceptionally(cause)) {
                    synchronized(lock) { sessions.remove(sessionId, session) }
                }
            }
        return session
    }

    /** Runs [sessionId]'s attempts until one completes [session], or returns why the supervisor gave up. */
    private suspend fun <I, O> attempts(
        agent: SupervisedAgent<I, O>,
        sessionId: String,
        input: I,
        session: Session,
    ): SupervisedSessionFailedException? {
        var attempts = 0
        while (true) {
            val number =
                synchronized(lock) { (lastAttempts[sessionId] ?: 0).inc().also { lastAttempts[sessionId] = it } }
            attempts++
            val outcome =
                outcomeOf(Attempt(sessionId, number, epoch = null)) {
                    Json.encodeToString(agent.output, agent.run(input, sessionId))
                }
            val failure = outcome.exceptionOrNull()
            if (failure == null) {
                val _ = session.outputJson.complete(outcome.getOrThrow())
                return null
            }
            if (attempts >= maxAttempts || !retryOn(failure)) {
                return SupervisedSessionFailedException(sessionId, attempts, failure)
            }
        }
    }

    public companion object {
        /** [LocalSupervisor]'s default number of attempts per session. */
        public const val DEFAULT_MAX_ATTEMPTS: Int = 3

        /**
         * [LocalSupervisor]'s default retry predicate: `false` if [failure] or one of its causes is a
         * [FencedOutException] (a later attempt owns the run), a [ProgramMismatchException], a
         * [ReplayDivergedException] or a [CodeModeSetupException], such as a
         * [DurableCodeModeSetupException][dev.alessandrojcm.codemode.durable.DurableCodeModeSetupException] (running
         * again would fail the same way); `true` for anything else.
         */
        public fun isRetryable(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause.takeIf { cause -> cause !== it } }
                .none {
                    it is FencedOutException ||
                        it is ProgramMismatchException ||
                        it is ReplayDivergedException ||
                        it is CodeModeSetupException
                }
    }
}
