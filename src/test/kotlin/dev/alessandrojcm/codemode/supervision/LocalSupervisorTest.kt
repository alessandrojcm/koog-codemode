package dev.alessandrojcm.codemode.supervision

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.ProgramMismatchException
import dev.alessandrojcm.codemode.durable.ReplayDivergedException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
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
 * An agent that records the attempt each run gets, then fails while [failures] has failures left and otherwise returns
 * its input upper-cased.
 */
private class Recorder(
    vararg failures: Throwable,
    name: String = "recorder",
) {
    private val pending = ArrayDeque(failures.toList())
    val attempts = MutableStateFlow(emptyList<Attempt?>())

    val agent =
        SupervisedAgent(name, String.serializer(), String.serializer()) { input, _ ->
            attempts.update { it + currentCoroutineContext()[Attempt] }
            val failure = synchronized(pending) { pending.removeFirstOrNull() }
            if (failure != null) throw failure
            input.uppercase()
        }

    val numbers: List<Long?> get() = attempts.value.map { it?.number }
}

/** What [LocalSupervisor] does beyond the [Supervisor] contract, which [LocalSupervisorContractTest] checks. */
class LocalSupervisorTest {
    @Test
    fun `attempts are numbered from 1 and take each journal's next epoch`() =
        runTest {
            val recorder = Recorder(Flaky(), Flaky())
            val supervisor = LocalSupervisor(maxAttempts = 3, scope = backgroundScope)

            val output = supervisor.run(recorder.agent, "s", "hello")

            assertEquals("HELLO", output)
            assertEquals(listOf(1L, 2L, 3L), recorder.numbers)
            assertEquals(listOf(null, null, null), recorder.attempts.value.map { it?.epoch })
        }

    @Test
    fun `it gives up with the last failure itself as the cause`() =
        runTest {
            val last = Flaky()
            val recorder = Recorder(Flaky(), last)
            val supervisor = LocalSupervisor(maxAttempts = 2, scope = backgroundScope)

            val failure = assertFailsWith<SupervisedSessionFailedException> { supervisor.run(recorder.agent, "s", "x") }

            assertSame(last, failure.cause)
        }

    @Test
    fun `fenced-out, mismatched and diverged program runs are not retryable by default`() {
        assertTrue(LocalSupervisor.isRetryable(Flaky()))
        assertFalse(LocalSupervisor.isRetryable(FencedOutException("r", 1, "test")))
        assertFalse(LocalSupervisor.isRetryable(ProgramMismatchException("r")))
        assertFalse(LocalSupervisor.isRetryable(ReplayDivergedException("r", 0, "test")))
        assertFalse(LocalSupervisor.isRetryable(IllegalStateException("wrapped", ProgramMismatchException("r"))))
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
    fun `a session run again after the supervisor gave up starts again, continuing its attempt numbers`() =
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
