package dev.alessandrojcm.codemode.supervision

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.ProgramMismatchException
import dev.alessandrojcm.codemode.durable.ReplayDivergedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The [Supervisor] contract as tests. To check a supervisor, extend this class in its tests and implement [supervisor].
 *
 * ```kotlin
 * class LeaseSupervisorTest : SupervisorContract() {
 *     override suspend fun supervisor(agents: List<SupervisedAgent<*, *>>, maxAttempts: Int): Supervisor {
 *         workers.start(agents) // a distributed supervisor registers the agents on its workers
 *         return LeaseSupervisor(leases, maxAttempts = maxAttempts, retryDelay = 10.milliseconds)
 *     }
 *
 *     override fun closeSupervisor() = workers.stopAll()
 * }
 * ```
 *
 * Each test calls [supervisor] once, before running any session, with every agent it runs, so a distributed supervisor
 * can register them on its workers first. The agents are [String] to [String], with `String.serializer()` for input
 * and output, and in-memory state: run them in this JVM. Sessions use fresh ids in every test. After each test,
 * [closeSupervisor] releases what [supervisor] set up.
 *
 * The tests check what any supervisor shows from outside, in a run where no node dies:
 *
 * - a session runs to completion, with `Attempt(sessionId, 1, …)` in the agent's coroutine context and its session id
 *   passed to the agent;
 * - after an ordinary exception from the agent, the session runs again, until an attempt completes or [maxAttempts
 *   ][supervisor] have run; then [Supervisor.run] throws [SupervisedSessionFailedException];
 * - a [FencedOutException], [ProgramMismatchException] or [ReplayDivergedException], thrown or as a cause, ends the
 *   session after one attempt;
 * - concurrent [Supervisor.run] calls for a session, and calls for a completed one, get the same output from one run
 *   of the agent; cancelling a caller leaves its session running;
 * - different sessions run independently and concurrently, while a session's attempts never overlap.
 *
 * Some behaviour is the implementation's choice, so the tests check what every reasonable choice satisfies:
 *
 * - **Epochs.** Within a session, [Attempt.epoch] is either `null` for every attempt (a supervisor running attempts
 *   one after another in one process) or positive and strictly increasing (a distributed one).
 * - **After giving up.** A later [Supervisor.run] for a session the supervisor gave up on may report the same failure
 *   without running the agent, or start the session again; either way it throws [SupervisedSessionFailedException]
 *   here, and any attempt it runs is numbered above every earlier one.
 * - **Failure causes.** A failure may reach the caller as the agent's exception, or translated, as a distributed
 *   supervisor reports a remote exception. Override [exceptionType] to name the exception a translated failure stands
 *   for; the tests look for the expected exception anywhere in the cause chain.
 *
 * Attempts of a session may overlap after a node dies (Temporal times out a node that is still running); epochs fence
 * those out, and no test here kills a node.
 */
abstract class SupervisorContract {
    /**
     * A supervisor able to run [agents], giving a session at most [maxAttempts] attempts before it gives up, and
     * retrying a failed attempt after a short delay (tens of milliseconds) so the tests stay fast.
     */
    protected abstract suspend fun supervisor(
        agents: List<SupervisedAgent<*, *>>,
        maxAttempts: Int,
    ): Supervisor

    /** Releases what [supervisor] set up, after each test. Does nothing by default. */
    protected open fun closeSupervisor() {}

    /**
     * The fully qualified class name of the exception [failure] stands for: by default its own class. A supervisor that
     * reports an agent's exception as another type, such as Temporal's `ApplicationFailure`, returns the original
     * exception's class name, for example the failure's `type`.
     */
    protected open fun exceptionType(failure: Throwable): String = failure.javaClass.name

    @AfterTest
    fun close() {
        closeSupervisor()
    }

    @Test
    fun `a session runs to completion and returns the agent's output`() =
        runTest {
            val probe = Probe { input, _ -> input.uppercase() }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)

            assertEquals("HELLO", supervisor.run(probe.agent, "complete", "hello"))
            assertAttempts(probe, "complete", count = 1)
        }

    @Test
    fun `a session runs again after a retryable failure, with increasing attempt numbers and epochs`() =
        runTest {
            val probe = Probe { input, attempt -> if (attempt.number < 3) throw RetryableFailure() else input }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)

            assertEquals("hello", supervisor.run(probe.agent, "retried", "hello"))
            assertAttempts(probe, "retried", count = 3)
        }

    @Test
    fun `concurrent runs of a new session start it once`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val probe =
                Probe { input, _ ->
                    release.await()
                    input.uppercase()
                }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)

            val callers = List(CONCURRENT_CALLERS) { async { supervisor.run(probe.agent, "raced", "hello") } }
            probe.started.await()
            val _ = release.complete(Unit)

            assertEquals(List(CONCURRENT_CALLERS) { "HELLO" }, callers.awaitAll())
            assertAttempts(probe, "raced", count = 1)
        }

    @Test
    fun `a run for a running session attaches to it`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val probe =
                Probe { input, _ ->
                    release.await()
                    input.uppercase()
                }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)

            val first = async { supervisor.run(probe.agent, "attached", "hello") }
            probe.started.await()
            val others = List(CONCURRENT_CALLERS) { async { supervisor.run(probe.agent, "attached", "ignored") } }
            val _ = release.complete(Unit)

            assertEquals(List(CONCURRENT_CALLERS + 1) { "HELLO" }, (listOf(first) + others).awaitAll())
            assertAttempts(probe, "attached", count = 1)
        }

    @Test
    fun `a run for a completed session returns its output without running the agent`() =
        runTest {
            val probe = Probe { input, _ -> input.uppercase() }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)
            val first = supervisor.run(probe.agent, "completed", "hello")

            val again = supervisor.run(probe.agent, "completed", "other input")

            assertEquals("HELLO", first)
            assertEquals(first, again)
            assertAttempts(probe, "completed", count = 1)
        }

    @Test
    fun `durable failures end the session after one attempt, thrown or as a cause`() =
        runTest {
            val failures =
                mapOf(
                    "fenced" to FencedOutException("fenced:run", 1, "a later attempt took over"),
                    "mismatch" to ProgramMismatchException("mismatch:run"),
                    "diverged" to ReplayDivergedException("diverged:run", 0, "another call"),
                    "wrapped" to IllegalStateException("agent failed", FencedOutException("wrapped:run", 1, "later")),
                )
            val expected =
                mapOf(
                    "fenced" to FencedOutException::class.java.name,
                    "mismatch" to ProgramMismatchException::class.java.name,
                    "diverged" to ReplayDivergedException::class.java.name,
                    "wrapped" to FencedOutException::class.java.name,
                )
            val probe = Probe { _, attempt -> throw checkNotNull(failures[attempt.sessionId]) }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)

            for ((sessionId, type) in expected) {
                val failure =
                    assertFailsWith<SupervisedSessionFailedException>(sessionId) {
                        supervisor.run(probe.agent, sessionId, "x")
                    }

                assertEquals(sessionId, failure.sessionId)
                assertEquals(1, failure.attempts, sessionId)
                assertCausedBy(type, failure)
                assertAttempts(probe, sessionId, count = 1)
            }
        }

    @Test
    fun `a session that runs out of attempts fails, and a later run fails too`() =
        runTest {
            val maxAttempts = 2
            val probe = Probe { _, _ -> throw RetryableFailure() }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts)

            val failure =
                assertFailsWith<SupervisedSessionFailedException> { supervisor.run(probe.agent, "exhausted", "x") }

            assertEquals("exhausted", failure.sessionId)
            assertEquals(maxAttempts.toLong(), failure.attempts)
            assertCausedBy(RetryableFailure::class.java.name, failure)
            assertAttempts(probe, "exhausted", count = maxAttempts)

            val again =
                assertFailsWith<SupervisedSessionFailedException> { supervisor.run(probe.agent, "exhausted", "x") }

            assertEquals("exhausted", again.sessionId)
            assertCausedBy(RetryableFailure::class.java.name, again)
            // The supervisor either kept the failure or ran the session again, never reusing an attempt number.
            assertAttempts(probe, "exhausted", count = null)
        }

    @Test
    fun `cancelling a caller does not cancel the session`() =
        runTest {
            val release = CompletableDeferred<Unit>()
            val probe =
                Probe { input, _ ->
                    release.await()
                    input.uppercase()
                }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)
            val caller = async { supervisor.run(probe.agent, "abandoned", "hello") }
            probe.started.await()

            caller.cancelAndJoin()
            val attached = async { supervisor.run(probe.agent, "abandoned", "hello") }
            val _ = release.complete(Unit)

            assertEquals("HELLO", attached.await())
            assertAttempts(probe, "abandoned", count = 1)
        }

    @Test
    fun `different sessions run independently and concurrently`() =
        runTest {
            val bothStarted = CompletableDeferred<Unit>()
            val running = AtomicInteger()
            val probe =
                Probe { input, _ ->
                    if (running.incrementAndGet() == 2) {
                        val _ = bothStarted.complete(Unit)
                    }
                    // Neither session can finish until the other has started.
                    bothStarted.await()
                    "$input done"
                }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)

            val a = async { supervisor.run(probe.agent, "independent-a", "a") }
            val b = async { supervisor.run(probe.agent, "independent-b", "b") }

            assertEquals(listOf("a done", "b done"), listOf(a, b).awaitAll())
            assertAttempts(probe, "independent-a", count = 1)
            assertAttempts(probe, "independent-b", count = 1)
        }

    @Test
    fun `no two attempts of a session run at once`() =
        runTest {
            val probe =
                Probe { input, attempt ->
                    // Give a second attempt, wrongly started, the chance to run alongside this one.
                    repeat(OVERLAP_YIELDS) { yield() }
                    if (attempt.number < 3) throw RetryableFailure()
                    input
                }
            val supervisor = supervisor(listOf(probe.agent), maxAttempts = 3)

            val outputs =
                List(CONCURRENT_CALLERS) { async { supervisor.run(probe.agent, "serial", "hello") } }.awaitAll()

            assertEquals(List(CONCURRENT_CALLERS) { "hello" }, outputs)
            assertAttempts(probe, "serial", count = 3)
        }

    /**
     * Checks [sessionId]'s attempts in [probe]: [count] of them if not `null`, numbered from 1 and strictly increasing,
     * each with the session's id in its [Attempt] and passed to the agent, with valid epochs, and never overlapping.
     */
    private fun assertAttempts(
        probe: Probe,
        sessionId: String,
        count: Int?,
    ) {
        val entries = probe.entries(sessionId)
        if (count != null) assertEquals(count, entries.size, "attempts of $sessionId: $entries")
        val attempts = entries.map { it.attempt }
        entries.forEach {
            assertEquals(sessionId, it.sessionId, "the session id passed to the agent")
            assertEquals(sessionId, it.attempt.sessionId, "the session id in the agent's Attempt")
        }
        assertEquals(1, attempts.firstOrNull()?.number, "the first attempt's number, in $attempts")
        assertTrue(attempts.zipWithNext().all { (a, b) -> a.number < b.number }, "increasing numbers: $attempts")
        val epochs = attempts.map { it.epoch }
        val given = epochs.filterNotNull()
        val allNull = given.isEmpty()
        val increasing = given.size == epochs.size && given.first() > 0 && given.zipWithNext().all { (a, b) -> a < b }
        assertTrue(allNull || increasing, "epochs all null, or positive and increasing: $epochs")
        assertEquals(0, probe.overlaps(sessionId), "attempts of $sessionId that started while another ran")
    }

    /** Fails unless [failure]'s cause chain holds an exception of class [type], as [exceptionType] names it. */
    private fun assertCausedBy(
        type: String,
        failure: SupervisedSessionFailedException,
    ) {
        val chain = generateSequence(failure.cause) { it.cause.takeIf { cause -> cause !== it } }.take(MAX_CAUSES)
        if (chain.none { exceptionType(it) == type }) {
            fail("expected $type in the cause chain of $failure: ${chain.map { exceptionType(it) }.toList()}")
        }
    }

    /** What an attempt saw: the session id passed to the agent and the [Attempt] in its coroutine context. */
    private data class Entry(
        val sessionId: String,
        val attempt: Attempt,
    )

    /**
     * An agent named [NAME] that records every attempt, counts attempts of a session that start while another runs,
     * and then runs [body]. [started] completes when the first attempt starts.
     */
    private class Probe(
        body: suspend (input: String, attempt: Attempt) -> String,
    ) {
        private val entries = CopyOnWriteArrayList<Entry>()
        private val running = ConcurrentHashMap<String, AtomicInteger>()
        private val overlaps = ConcurrentHashMap<String, AtomicInteger>()
        val started = CompletableDeferred<Unit>()

        val agent =
            SupervisedAgent(NAME, String.serializer(), String.serializer()) { input, sessionId ->
                val attempt = checkNotNull(currentCoroutineContext()[Attempt]) { "no Attempt in the agent's context" }
                entries += Entry(sessionId, attempt)
                val current = running.computeIfAbsent(sessionId) { AtomicInteger() }
                if (current.incrementAndGet() > 1) {
                    val _ = overlaps.computeIfAbsent(sessionId) { AtomicInteger() }.incrementAndGet()
                }
                val _ = started.complete(Unit)
                try {
                    body(input, attempt)
                } finally {
                    val _ = current.decrementAndGet()
                }
            }

        fun entries(sessionId: String): List<Entry> =
            entries.filter { it.sessionId == sessionId || it.attempt.sessionId == sessionId }

        fun overlaps(sessionId: String): Int = overlaps[sessionId]?.get() ?: 0
    }

    /** An ordinary agent failure, which supervisors retry. */
    private class RetryableFailure : RuntimeException("retry me")

    private companion object {
        const val NAME = "supervisor-contract"
        const val CONCURRENT_CALLERS = 4
        const val OVERLAP_YIELDS = 10
        const val MAX_CAUSES = 32
    }
}
