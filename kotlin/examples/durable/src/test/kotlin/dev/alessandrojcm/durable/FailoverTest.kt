package dev.alessandrojcm.durable

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.jdbc.JdbcJournalStore
import dev.alessandrojcm.codemode.jdbc.JdbcSchema
import dev.alessandrojcm.codemode.jdbc.JdbcSnapshotStore
import dev.alessandrojcm.codemode.supervision.Attempt
import dev.alessandrojcm.codemode.temporal.SessionRetryPolicy
import dev.alessandrojcm.codemode.temporal.TemporalSupervisor
import dev.alessandrojcm.codemode.temporal.TemporalSupervisorOptions
import dev.alessandrojcm.codemode.temporal.registerSupervisedAgents
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import io.temporal.activity.ActivityExecutionContext
import io.temporal.common.interceptors.ActivityInboundCallsInterceptor
import io.temporal.common.interceptors.ActivityInboundCallsInterceptorBase
import io.temporal.common.interceptors.WorkerInterceptorBase
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.worker.WorkerFactory
import io.temporal.worker.WorkerFactoryOptions
import io.temporal.worker.WorkerOptions
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.runTest
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val TASK_QUEUE = "durable-sessions"
private const val SESSION = "session-1"
private const val RUN_CODE_CALL_ID = "call-1"
private const val RUN_ID = "$SESSION:$RUN_CODE_CALL_ID"
private const val QUESTION = "Add up the numbers from 1 to 8."
private const val ANSWER = "The sum is 36."

/** Eight dependent calls, one per number: call `i` (from 0) adds `i + 1`. */
private val PROGRAM =
    """
    let total = 0
    for (let i = 1; i <= 8; i++) {
      total = await tools.add({ a: total, b: i })
    }
    return total
    """.trimIndent()

/** The call worker A dies in: its sixth, adding 6, after A has saved the snapshot after four results. */
private const val FATAL_ADDEND = 6

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/** One execution of `add`, on [node], in [attempt]. */
private data class Execution(
    val node: String,
    val attempt: Attempt?,
    val call: Adder.Call,
)

/**
 * Durable code mode end to end, across two worker nodes: a session supervised by [TemporalSupervisor] in Temporal's
 * in-process test server, journals and snapshots in an embedded PostgreSQL, checkpoints in a directory both nodes
 * share, and a mock LLM. Worker A dies in the middle of the program, after a snapshot; worker B takes the session over.
 *
 * The two nodes run in this JVM, but share nothing a real deployment wouldn't: each has its own agent, tools, LLM
 * client, database pool and Temporal worker. A's death is simulated the way Temporal sees one: its heartbeats stop
 * reaching the server, and its call in flight never returns until the test lets it, long after B has taken over.
 */
class FailoverTest {
    private val postgres =
        EmbeddedPostgres
            .builder()
            // Slow CI machines, Windows above all, can take longer than the default 10 s to start a cluster.
            .setPGStartupWait(Duration.ofSeconds(60))
            .start()
    private val pools = mutableListOf<HikariDataSource>()
    private val checkpointsDir = Files.createTempDirectory("durable-example-checkpoints")
    private val temporal =
        TestWorkflowEnvironment.newInstance(TestEnvironmentOptions.newBuilder().setUseTimeskipping(false).build())
    private val factories = mutableListOf<WorkerFactory>()

    private val executions = MutableStateFlow(emptyList<Execution>())

    /** Short heartbeat timeouts and retry intervals, so that a failover takes about a second. */
    private val supervisor =
        TemporalSupervisor(
            temporal.workflowClient,
            TASK_QUEUE,
            TemporalSupervisorOptions(
                heartbeatInterval = 100.milliseconds,
                heartbeatTimeout = 1.seconds,
                startToCloseTimeout = 30.seconds,
                retry = SessionRetryPolicy(3, 50.milliseconds, 1.0, 50.milliseconds),
            ),
        )

    @AfterTest
    @OptIn(ExperimentalPathApi::class)
    fun tearDown() {
        factories.forEach { it.shutdownNow() }
        temporal.close()
        pools.forEach { it.close() }
        postgres.close()
        checkpointsDir.deleteRecursively()
    }

    @Test
    fun `a session fails over mid-program and resumes from its snapshot and journal without repeating work`() =
        runTest(timeout = 60.seconds) {
            JdbcSchema.create(pool())

            // A run asks for a snapshot once two more results are delivered, and takes it when the program next stops,
            // which may be after another result on a slow machine. So the call A makes after two results, and the one
            // after four, return only once a snapshot of exactly those results is stored: A's snapshots cover 2 and 4
            // results, whatever the timing. Worker A then dies in the call adding 6, before a third is due.
            val dead = CompletableDeferred<Unit>()
            val zombieReturns = CompletableDeferred<Unit>()
            val a =
                Node("A", dies = dead) { call ->
                    when (val addend = call.args.b) {
                        3, 5 -> {
                            savedSnapshots.first { it >= addend - 1 }
                        }

                        FATAL_ADDEND -> {
                            dead.complete(Unit)
                            zombieReturns.await()
                        }
                    }
                }
            a.start()
            val session = async { supervisor.run(a.agent.supervised, SESSION, QUESTION) }
            dead.await()
            // Worker B joins once A is dead; A's one activity slot is still held by its zombie attempt.
            val b = Node("B")
            b.start()

            assertEquals(ANSWER, session.await())

            // A asked the LLM for the program; B restored the graph from A's checkpoint and only sent the results.
            assertEquals(1, a.llmCalls.get())
            assertEquals(1, b.llmCalls.get())
            // A ran the calls adding 1 to 6, dying in the last; B ran 6 again, then 7 and 8. B resumed from the
            // snapshot after four results, so it made no call adding 1 to 4; the journal answered the call adding 5.
            assertEquals(listOf(1, 2, 3, 4, 5, 6), addends("A"))
            assertEquals(listOf(6, 7, 8), addends("B"))
            assertOnlyTheCallInFlightRanTwice()

            val recovered = b.reports.value.single()
            assertEquals(
                ProgramRunReport(
                    runId = RUN_ID,
                    epoch = 2,
                    resumedFromSnapshot = 4,
                    replayedCalls = 1,
                    liveCalls = 3,
                    returnedRecordedOutput = false,
                    failure = null,
                ),
                recovered,
            )
            val journals = JdbcJournalStore(pool())
            val journal = checkNotNull(journals.read(RUN_ID))
            assertEquals(2, journal.epoch)
            assertEquals("""{"type":"success","value":36}""", journal.programResultJson)
            assertEquals((1..8).toList(), journal.calls.map { addend(it.argumentsJson) })
            assertNull(JdbcSnapshotStore(pool()).latest(RUN_ID, a.savedBuild.value), "a finished run's snapshots go")

            // A's zombie call finally returns: its result can't be journaled at A's old epoch, and A's run stops.
            zombieReturns.complete(Unit)
            val fenced = a.reports.first { it.isNotEmpty() }.single()
            assertIs<FencedOutException>(fenced.failure)
            assertEquals(1, fenced.epoch)
            assertEquals(journal.calls, checkNotNull(journals.read(RUN_ID)).calls, "the journal is unchanged")
        }

    /**
     * A worker node: its own database pool, LLM client, agent and Temporal worker. Its `add` tool records each
     * execution, then runs [onCall]. Once [dies] completes, its heartbeats stop reaching Temporal.
     */
    private inner class Node(
        val name: String,
        private val dies: CompletableDeferred<Unit>? = null,
        onCall: suspend Node.(Adder.Call) -> Unit = {},
    ) {
        val llmCalls = AtomicInteger()
        val reports = MutableStateFlow(emptyList<ProgramRunReport>())

        /** The most delivered results of a snapshot this node has stored, and the build that wrote it. */
        val savedSnapshots = MutableStateFlow(0L)
        val savedBuild = MutableStateFlow("")

        private val pool = pool()
        private val adder =
            Adder { call ->
                record(name, call)
                onCall(call)
            }
        val agent =
            SummingAgent(
                mockLLM(),
                model,
                adder,
                postgresStorage(pool, checkpointsDir).let {
                    DurableStorage(it.journal, it.checkpoints, Watched(JdbcSnapshotStore(pool)))
                },
                installFeatures = { handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } } },
                durable = {
                    snapshotEvery = 2
                    onProgramRun { report -> reports.update { it + report } }
                },
            )

        fun start() {
            val factory =
                WorkerFactory.newInstance(
                    temporal.workflowClient,
                    WorkerFactoryOptions
                        .newBuilder()
                        .apply { if (dies != null) setWorkerInterceptors(Mortal(dies)) }
                        .build(),
                )
            factories += factory
            // One attempt at a time: a dead node's zombie attempt keeps it from taking the next one.
            val worker =
                factory
                    .newWorker(TASK_QUEUE, WorkerOptions.newBuilder().setMaxConcurrentActivityExecutionSize(1).build())
            registerSupervisedAgents(worker, listOf(agent.supervised))
            factory.start()
        }

        private fun mockLLM() =
            getMockExecutor {
                mockLLMProgram(PROGRAM, RUN_CODE_CALL_ID) onRequestEquals QUESTION
                mockLLMAnswer(ANSWER) onRequestContains "36"
                mockLLMAnswer("unexpected request").asDefaultResponse
            }

        /** The node's snapshot store, noting what it has stored. */
        private inner class Watched(
            private val store: SnapshotStore,
        ) : SnapshotStore by store {
            override suspend fun put(snapshot: ProgramSnapshot) {
                store.put(snapshot)
                savedBuild.value = snapshot.build
                savedSnapshots.update { maxOf(it, snapshot.delivered) }
            }
        }
    }

    /** Each call ran once, but for the one in flight when A died, which ran on A and B with the same call key. */
    private fun assertOnlyTheCallInFlightRanTwice() {
        val byKey = executions.value.groupBy { it.call.callKey }
        assertEquals(8, byKey.size)
        val repeated = byKey.filterValues { it.size > 1 }
        assertEquals(1, repeated.size, "only the call in flight at the crash ran twice")
        val (onA, onB) = repeated.values.single()
        assertEquals(FATAL_ADDEND, onA.call.args.b)
        assertEquals(onA.call, onB.call, "with the same call key and arguments")
        assertEquals(Attempt(SESSION, 1, epoch = 1), onA.attempt)
        assertEquals(Attempt(SESSION, 2, epoch = 2), onB.attempt)
    }

    private fun pool(): HikariDataSource {
        val config = HikariConfig()
        config.jdbcUrl = postgres.getJdbcUrl("postgres", "postgres")
        config.maximumPoolSize = 4
        return HikariDataSource(config).also { pools += it }
    }

    private suspend fun record(
        node: String,
        call: Adder.Call,
    ) {
        val attempt = currentCoroutineContext()[Attempt]
        executions.update { it + Execution(node, attempt, call) }
    }

    private fun addends(node: String): List<Int> = executions.value.filter { it.node == node }.map { it.call.args.b }

    private fun addend(argsJson: String): Int =
        checkNotNull(Regex(""""b":(\d+)""").find(argsJson)).groupValues[1].toInt()
}

/** Delivers an activity's heartbeats until [dies] completes, then drops them, as if its node had lost its link. */
private class Mortal(
    private val dies: CompletableDeferred<Unit>,
) : WorkerInterceptorBase() {
    override fun interceptActivity(next: ActivityInboundCallsInterceptor): ActivityInboundCallsInterceptor =
        object : ActivityInboundCallsInterceptorBase(next) {
            override fun init(context: ActivityExecutionContext) {
                super.init(Heartbeats(context))
            }
        }

    private inner class Heartbeats(
        private val context: ActivityExecutionContext,
    ) : ActivityExecutionContext by context {
        override fun <V> heartbeat(details: V) {
            if (!dies.isCompleted) context.heartbeat(details)
        }
    }
}
