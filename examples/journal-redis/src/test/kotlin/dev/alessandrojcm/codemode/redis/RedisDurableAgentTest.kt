package dev.alessandrojcm.codemode.redis

import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.redis.demo.ANSWER
import dev.alessandrojcm.codemode.redis.demo.NodeCrash
import dev.alessandrojcm.codemode.redis.demo.QUESTION
import dev.alessandrojcm.codemode.redis.demo.RUN_CODE_CALL_ID
import dev.alessandrojcm.codemode.redis.demo.SpellingAgent
import dev.alessandrojcm.codemode.redis.demo.Steps
import dev.alessandrojcm.codemode.redis.demo.WatchedSnapshotStore
import dev.alessandrojcm.codemode.redis.demo.spellingStorage
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The demo's wiring with a mock LLM: an agent with `DurableCodeMode` on [RedisJournalStore] and [RedisSnapshotStore],
 * and `Persistence`, crashes mid-program and recovers through [LocalSupervisor], with its journal and snapshots in a
 * real Redis.
 */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisDurableAgentTest {
    private val prefix = redis.freshPrefix()
    private val checkpoints = InMemoryPersistenceStorageProvider()
    private val reports = ConcurrentLinkedQueue<ProgramRunReport>()

    /**
     * A node: its own connection to Redis and its own stores, sharing only Redis and the checkpoints. Its `step` tool
     * comes from [steps], given the node's snapshot store.
     */
    private inner class Node(
        name: String,
        makeSteps: (WatchedSnapshotStore) -> Steps,
    ) {
        private val connection = redis.connect(name)
        val journal = RedisJournalStore(connection, prefix)
        val snapshots = WatchedSnapshotStore(RedisSnapshotStore(connection, prefix))
        val steps = makeSteps(snapshots)
        val agent = SpellingAgent(spellingStorage(journal, snapshots, checkpoints), steps) { reports += it }
    }

    @Test
    fun `a session that crashed mid-program resumes from its snapshot and journal in Redis`() =
        runTest(timeout = 60.seconds) {
            val session = "session-1"
            val runId = "$session:$RUN_CODE_CALL_ID"
            val node =
                Node("node") { snapshots ->
                    // The library stores snapshots in the background: die only once the one after b is in Redis.
                    Steps(crashAt = "c", beforeCrash = { snapshots.stored.first { it >= 2 } })
                }

            val answer = LocalSupervisor(scope = backgroundScope).run(node.agent.supervised, session, QUESTION)

            assertEquals(ANSWER, answer)
            // Attempt 1 ran a and b, snapshotting after each, and died in c. Attempt 2 resumed after b, so it made no
            // call for a or b: c, in flight at the snapshot, ran again live, then d.
            assertEquals(listOf("a", "b", "c", "c", "d"), node.steps.calls)
            val (crashed, resumed) = reports.toList()
            assertIs<NodeCrash>(crashed.failure)
            assertEquals(ProgramRunReport(runId, 1, null, 0, 2, false, crashed.failure, unjournaledCalls = 1), crashed)
            assertEquals(ProgramRunReport(runId, 2, 2, 0, 2, false, null), resumed)

            // Redis holds the finished journal, and no snapshots any more.
            val keys = RedisKeys(prefix)
            val stored = redis.admin.sync()
            assertEquals("2", stored.hget(keys.run(runId).decodeToString(), "epoch"))
            assertEquals(
                """{"type":"success","value":"abcd"}""",
                stored.hget(keys.run(runId).decodeToString(), "output"),
            )
            val records = redis.admin.assertConsistent(prefix, runId)
            assertEquals(listOf("a", "b", "c", "d").map { """{"name":"$it"}""" }, records.map { it.argumentsJson })
            assertEquals(0, stored.exists(keys.snapshots(runId).decodeToString()), "a finished run's snapshots go")
        }

    @Test
    fun `a new process, with new connections and stores, resumes a session an earlier one left half-done`() =
        runTest(timeout = 60.seconds) {
            val session = "session-2"
            val runId = "$session:$RUN_CODE_CALL_ID"
            val steps = Steps(crashAt = "c")
            val first = Node("first-process") { steps }
            val _ =
                assertFailsWith<SupervisedSessionFailedException> {
                    LocalSupervisor(maxAttempts = 1, scope = backgroundScope)
                        .run(first.agent.supervised, session, QUESTION)
                }

            // Only Redis and the checkpoints carry over: a fresh supervisor, connection, stores and agent.
            val second = Node("second-process") { steps }
            val answer = LocalSupervisor(scope = backgroundScope).run(second.agent.supervised, session, QUESTION)

            // CI once saw the mock LLM's "unexpected request" here: a program run failed at c with an "Unexpected
            // callback error", which the reports show only if they are printed with the failure.
            val seen = "steps ${steps.calls}, program runs ${reports.toList()}"
            assertEquals(ANSWER, answer, seen)
            assertEquals(listOf("a", "b", "c", "c", "d"), steps.calls, seen)
            val journal = checkNotNull(second.journal.read(runId))
            assertEquals(2, journal.epoch, "the new process took the journal's next epoch")
            assertEquals("""{"type":"success","value":"abcd"}""", journal.programResultJson)
            val recovered = reports.last()
            assertEquals(2, recovered.epoch)
            // Whether it resumed from a snapshot or replayed a and b, it ran only c and d live.
            assertEquals(2, recovered.liveCalls)
        }

    companion object {
        @Container
        @JvmField
        val redis = RedisContainer()
    }
}
