package dev.alessandrojcm.codemode.supervision

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.ProgramMismatchException
import dev.alessandrojcm.codemode.durable.ReplayDivergedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

private class Flaky : RuntimeException("flaky")

/**
 * An agent that records the attempt each run gets, waits for [gate] if one is set, then fails while [failures] has
 * failures left and otherwise returns its input upper-cased.
 */
private class Recorder(
    vararg failures: Throwable,
    val gate: CompletableDeferred<Unit>? = null,
    name: String = "recorder",
) {
    private val pending = ArrayDeque(failures.toList())
    val attempts = MutableStateFlow(emptyList<Attempt?>())

    val agent =
        SupervisedAgent(name, String.serializer(), String.serializer()) { input, sessionId ->
            attempts.update { it + currentCoroutineContext()[Attempt] }
            assertEquals(sessionId, currentCoroutineContext()[Attempt]?.sessionId)
            gate?.await()
            val failure = synchronized(pending) { pending.removeFirstOrNull() }
            if (failure != null) throw failure
            input.uppercase()
        }

    val numbers: List<Long?> get() = attempts.value.map { it?.number }
}

class LocalSupervisorTest {
    @Test
    fun `attempts are numbered from 1 and retried until one completes`() =
        runTest {
            val recorder = Recorder(Flaky(), Flaky())
            val supervisor = LocalSupervisor(maxAttempts = 3, scope = backgroundScope)

            val output = supervisor.run(recorder.agent, "s", "hello")

            assertEquals("HELLO", output)
            assertEquals(listOf(1L, 2L, 3L), recorder.numbers)
            assertEquals(
                listOf(null, null, null),
                recorder.attempts.value.map { it?.epoch },
                "each takes the next epoch",
            )
        }

    @Test
    fun `it gives up after maxAttempts with the last failure as the cause`() =
        runTest {
            val last = Flaky()
            val recorder = Recorder(Flaky(), last)
            val supervisor = LocalSupervisor(maxAttempts = 2, scope = backgroundScope)

            val failure = assertFailsWith<SupervisedSessionFailedException> { supervisor.run(recorder.agent, "s", "x") }

            assertEquals("s", failure.sessionId)
            assertEquals(2, failure.attempts)
            assertSame(last, failure.cause)
        }

    @Test
    fun `fenced-out, mismatched and diverged program runs are not retried by default`() =
        runTest {
            val unretryable =
                listOf(
                    FencedOutException("r", 1, "test"),
                    ProgramMismatchException("r"),
                    ReplayDivergedException("r", 0, "test"),
                    IllegalStateException("wrapped", FencedOutException("r", 1, "test")),
                )
            unretryable.forEachIndexed { i, cause ->
                val recorder = Recorder(cause)
                val supervisor = LocalSupervisor(scope = backgroundScope)

                val failure =
                    assertFailsWith<SupervisedSessionFailedException> { supervisor.run(recorder.agent, "s$i", "x") }

                assertEquals(1, failure.attempts, "$cause")
                assertSame(cause, failure.cause)
            }
            assertTrue(LocalSupervisor.isRetryable(Flaky()))
            assertFalse(LocalSupervisor.isRetryable(ProgramMismatchException("r")))
        }

    @Test
    fun `retryOn decides which failures are retried`() =
        runTest {
            val recorder = Recorder(Flaky(), IllegalArgumentException("bad input"))
            val supervisor = LocalSupervisor(maxAttempts = 5, retryOn = { it is Flaky }, scope = backgroundScope)

            val failure = assertFailsWith<SupervisedSessionFailedException> { supervisor.run(recorder.agent, "s", "x") }

            assertEquals(2, failure.attempts)
            assertIs<IllegalArgumentException>(failure.cause)
        }

    @Test
    fun `concurrent runs of a session attach to the running attempt`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val recorder = Recorder(gate = gate)
            val supervisor = LocalSupervisor(scope = backgroundScope)

            val first = async { supervisor.run(recorder.agent, "s", "hello") }
            val _ = recorder.attempts.first { it.isNotEmpty() }
            val others = (1..3).map { async { supervisor.run(recorder.agent, "s", "ignored") } }
            val _ = gate.complete(Unit)

            assertEquals(List(4) { "HELLO" }, (listOf(first) + others).awaitAll())
            assertEquals(listOf(1L), recorder.numbers)
        }

    @Test
    fun `a completed session's output is returned without running it again`() =
        runTest {
            val recorder = Recorder()
            val supervisor = LocalSupervisor(scope = backgroundScope)
            val _ = supervisor.run(recorder.agent, "s", "hello")

            val again = supervisor.run(recorder.agent, "s", "other input")

            assertEquals("HELLO", again)
            assertEquals(listOf(1L), recorder.numbers)
        }

    @Test
    fun `cancelling a caller does not cancel the session`() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val recorder = Recorder(gate = gate)
            val supervisor = LocalSupervisor(scope = backgroundScope)
            val caller = launch { val _ = supervisor.run(recorder.agent, "s", "hello") }
            val _ = recorder.attempts.first { it.isNotEmpty() }

            caller.cancel()
            val _ = gate.complete(Unit)

            assertEquals("HELLO", supervisor.run(recorder.agent, "s", "hello"))
            assertEquals(listOf(1L), recorder.numbers)
        }

    @Test
    fun `a session run again after the supervisor gave up continues its attempt numbers`() =
        runTest {
            val recorder = Recorder(Flaky(), Flaky())
            val supervisor = LocalSupervisor(maxAttempts = 2, scope = backgroundScope)
            val _ = assertFailsWith<SupervisedSessionFailedException> { supervisor.run(recorder.agent, "s", "x") }

            val output = supervisor.run(recorder.agent, "s", "x")

            assertEquals("X", output)
            assertEquals(listOf(1L, 2L, 3L), recorder.numbers)
        }

    @Test
    fun `a session id belongs to one agent`() =
        runTest {
            val supervisor = LocalSupervisor(scope = backgroundScope)
            val _ = supervisor.run(Recorder().agent, "s", "x")

            val _ =
                assertFailsWith<IllegalArgumentException> {
                    supervisor.run(Recorder(name = "other").agent, "s", "x")
                }
        }
}
