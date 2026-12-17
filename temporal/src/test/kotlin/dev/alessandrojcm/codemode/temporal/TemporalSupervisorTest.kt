package dev.alessandrojcm.codemode.temporal

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.supervision.SupervisedAgent
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import io.temporal.activity.ActivityExecutionContext
import io.temporal.common.interceptors.ActivityInboundCallsInterceptor
import io.temporal.common.interceptors.ActivityInboundCallsInterceptorBase
import io.temporal.common.interceptors.WorkerInterceptorBase
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.TimeoutFailure
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.WorkerFactory
import io.temporal.worker.WorkerFactoryOptions
import io.temporal.worker.WorkerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.serializer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Runs [TemporalSupervisor] against Temporal's in-process test server, in real time (no time skipping), with short
 * timeouts and retry intervals so that heartbeat timeouts and retries take a second or two.
 */
class TemporalSupervisorTest {
    private val environment =
        TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder().setUseTimeskipping(false).build())
    private val factories = mutableListOf<WorkerFactory>()
    private val options =
        TemporalSupervisorOptions(
            heartbeatInterval = 100.milliseconds,
            heartbeatTimeout = 1.seconds,
            startToCloseTimeout = 30.seconds,
            retry =
                SessionRetryPolicy(
                    maxAttempts = 5,
                    initialInterval = 50.milliseconds,
                    backoffCoefficient = 1.0,
                    maximumInterval = 50.milliseconds,
                    nonRetryableExceptions = setOf(UserFatalException::class),
                ),
        )
    private val supervisor = TemporalSupervisor(environment.workflowClient, TASK_QUEUE, options)

    /** Every [Attempt] an agent saw in its coroutine context, in the order the attempts started. */
    private val attempts = CopyOnWriteArrayList<Attempt>()

    @AfterTest
    fun closeEnvironment() {
        factories.forEach { it.shutdownNow() }
        environment.close()
    }

    @Test
    fun `a session runs to completion and returns the agent's output`() =
        runTest {
            startWorker(agent { request, _ -> Greeting("hello ${request.name}") })

            val output =
                supervisor.run(agent { _, _ -> error("not called on the caller's side") }, "s1", Request("ada"))

            assertEquals(Greeting("hello ada"), output)
            assertEquals(listOf(Attempt("s1", 1, 1)), attempts)
        }

    @Test
    fun `a second run for a completed session attaches and returns the same output without running the agent`() =
        runTest {
            val runs = AtomicInteger()
            val greeter = agent { request, _ -> Greeting("hello ${request.name} #${runs.incrementAndGet()}") }
            startWorker(greeter)

            val first = supervisor.run(greeter, "s1", Request("ada"))
            val second = supervisor.run(greeter, "s1", Request("someone else"))

            assertEquals(Greeting("hello ada #1"), first)
            assertEquals(first, second)
            assertEquals(1, runs.get())
        }

    @Test
    fun `cancelling the caller leaves the session running, and a later run attaches to it`() =
        runTest {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runs = AtomicInteger()
            val greeter =
                agent { request, _ ->
                    runs.incrementAndGet()
                    started.complete(Unit)
                    release.await()
                    Greeting("hello ${request.name}")
                }
            startWorker(greeter)

            val caller = async { supervisor.run(greeter, "s1", Request("ada")) }
            started.await()
            caller.cancelAndJoin()
            val attached = async { supervisor.run(greeter, "s1", Request("ada")) }
            release.complete(Unit)

            assertEquals(Greeting("hello ada"), attached.await())
            assertEquals(1, runs.get())
            assertEquals(listOf(Attempt("s1", 1, 1)), attempts)
        }

    @Test
    fun `when a node stops heartbeating, the next attempt runs on another worker with a higher attempt number`() =
        runTest {
            val deadNodeStarted = CompletableDeferred<Unit>()
            // Attempt 1 holds the dead node's only slot and keeps running, unheard, as a zombie would; the dead node
            // takes no more attempts.
            startWorker(
                agent { _, _ ->
                    deadNodeStarted.complete(Unit)
                    awaitCancellation()
                },
                heartbeats = false,
                activitySlots = 1,
            )
            val session = async { supervisor.run(agent { _, _ -> error("not called") }, "s1", Request("ada")) }
            deadNodeStarted.await()
            startWorker(agent { request, _ -> Greeting("hello ${request.name} from attempt ${currentAttempt()}") })

            assertEquals(Greeting("hello ada from attempt 2"), session.await())
            assertEquals(listOf(Attempt("s1", 1, 1), Attempt("s1", 2, 2)), attempts)
        }

    @Test
    fun `attempt numbers increase across retries`() =
        runTest {
            startWorker(
                agent { request, _ ->
                    check(currentAttempt() >= 3) { "attempt ${currentAttempt()} fails" }
                    Greeting("hello ${request.name}")
                },
            )

            assertEquals(
                Greeting("hello ada"),
                supervisor.run(agent { _, _ -> error("not called") }, "s1", Request("ada")),
            )
            assertEquals((1L..3L).map { Attempt("s1", it, it) }, attempts)
        }

    @Test
    fun `a session whose retries run out fails, and stays failed without running its agent again`() =
        runTest {
            val failing = agent { _, _ -> error("always fails") }
            startWorker(failing)

            val failure =
                assertFailsWith<SupervisedSessionFailedException> { supervisor.run(failing, "s1", Request("ada")) }
            val again =
                assertFailsWith<SupervisedSessionFailedException> { supervisor.run(failing, "s1", Request("ada")) }

            assertEquals("s1", failure.sessionId)
            assertEquals(options.retry.maxAttempts.toLong(), failure.attempts)
            assertEquals(IllegalStateException::class.java.name, assertIs<ApplicationFailure>(failure.cause).type)
            assertEquals(failure.attempts, again.attempts)
            assertEquals((1L..options.retry.maxAttempts).map { Attempt("s1", it, it) }, attempts)
        }

    @Test
    fun `a durable failure ends the session after one attempt`() =
        runTest {
            startWorker(agent { _, _ -> throw FencedOutException("s1:call", 1, "a later attempt took over") })

            val failure =
                assertFailsWith<SupervisedSessionFailedException> {
                    supervisor.run(agent { _, _ -> error("not called") }, "s1", Request("ada"))
                }

            assertEquals(1, failure.attempts)
            assertEquals(FencedOutException::class.java.name, assertIs<ApplicationFailure>(failure.cause).type)
            assertEquals(listOf(Attempt("s1", 1, 1)), attempts)
        }

    @Test
    fun `a configured non-retryable exception anywhere in the cause chain ends the session`() =
        runTest {
            startWorker(agent { _, _ -> throw IllegalStateException("agent failed", UserFatalException()) })

            val failure =
                assertFailsWith<SupervisedSessionFailedException> {
                    supervisor.run(agent { _, _ -> error("not called") }, "s1", Request("ada"))
                }

            assertEquals(1, failure.attempts)
            assertEquals(listOf(Attempt("s1", 1, 1)), attempts)
        }

    @Test
    fun `an attempt that times out on every node counts all attempts`() =
        runTest {
            val supervisor =
                TemporalSupervisor(
                    environment.workflowClient,
                    TASK_QUEUE,
                    TemporalSupervisorOptions(
                        heartbeatInterval = 100.milliseconds,
                        heartbeatTimeout = 1.seconds,
                        retry = SessionRetryPolicy(2, 50.milliseconds, 1.0, 50.milliseconds),
                    ),
                )
            startWorker(agent { _, _ -> awaitCancellation() }, heartbeats = false)

            val failure =
                assertFailsWith<SupervisedSessionFailedException> {
                    supervisor.run(agent { _, _ -> error("not called") }, "s1", Request("ada"))
                }

            assertEquals(2, failure.attempts)
            assertIs<TimeoutFailure>(failure.cause)
            assertEquals(listOf(Attempt("s1", 1, 1), Attempt("s1", 2, 2)), attempts)
        }

    /** An agent named [AGENT] that records the [Attempt] in its coroutine context before running [body]. */
    private fun agent(body: suspend (Request, String) -> Greeting): SupervisedAgent<Request, Greeting> =
        SupervisedAgent(AGENT, serializer<Request>(), serializer<Greeting>()) { request, sessionId ->
            attempts += checkNotNull(currentCoroutineContext()[Attempt]) { "no Attempt in the agent's context" }
            assertEquals(sessionId, currentCoroutineContext()[Attempt]?.sessionId)
            body(request, sessionId)
        }

    /**
     * Starts a worker on [TASK_QUEUE] running [agent]. With [heartbeats] off, its heartbeats never reach Temporal. With
     * [activitySlots] set, it runs at most that many attempts at once, and polls for no more while they run.
     */
    @IgnorableReturnValue
    private fun startWorker(
        agent: SupervisedAgent<Request, Greeting>,
        heartbeats: Boolean = true,
        activitySlots: Int? = null,
    ): WorkerFactory {
        val factoryOptions =
            WorkerFactoryOptions
                .newBuilder()
                .apply { if (!heartbeats) setWorkerInterceptors(DeadNode()) }
                .build()
        val workerOptions =
            WorkerOptions
                .newBuilder()
                .apply { if (activitySlots != null) setMaxConcurrentActivityExecutionSize(activitySlots) }
                .build()
        val factory = WorkerFactory.newInstance(environment.workflowClient, factoryOptions)
        factories += factory
        registerSupervisedAgents(factory.newWorker(TASK_QUEUE, workerOptions), listOf(agent, unrelatedAgent))
        factory.start()
        return factory
    }

    private companion object {
        const val TASK_QUEUE = "supervised-sessions"
        const val AGENT = "greeter"

        /** Another agent on the same workers, to show agents are found by name. */
        val unrelatedAgent = SupervisedAgent("echo", String.serializer(), String.serializer()) { input, _ -> input }

        suspend fun currentAttempt(): Long = checkNotNull(currentCoroutineContext()[Attempt]).number
    }
}

@Serializable
data class Request(
    val name: String,
)

@Serializable
data class Greeting(
    val text: String,
)

class UserFatalException : RuntimeException("the agent cannot recover from this")

/** Drops every heartbeat an activity sends, as if its node had lost its connection to Temporal. */
private class DeadNode : WorkerInterceptorBase() {
    override fun interceptActivity(next: ActivityInboundCallsInterceptor): ActivityInboundCallsInterceptor =
        object : ActivityInboundCallsInterceptorBase(next) {
            override fun init(context: ActivityExecutionContext) {
                super.init(Unheard(context))
            }
        }

    private class Unheard(
        context: ActivityExecutionContext,
    ) : ActivityExecutionContext by context {
        override fun <V> heartbeat(details: V) {
            // Never sent.
        }
    }
}
