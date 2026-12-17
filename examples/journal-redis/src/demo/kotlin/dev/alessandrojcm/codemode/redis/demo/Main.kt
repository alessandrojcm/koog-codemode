package dev.alessandrojcm.codemode.redis.demo

import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.redis.RedisJournalStore
import dev.alessandrojcm.codemode.redis.RedisSnapshotStore
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import io.lettuce.core.RedisClient
import io.lettuce.core.codec.ByteArrayCodec
import io.lettuce.core.codec.StringCodec
import kotlinx.coroutines.flow.first
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.system.exitProcess

/** Where the demo keeps its keys, apart from anything else in the database. */
private const val KEY_PREFIX = "codemode-demo:"

/**
 * Runs [SpellingAgent] against the Redis at `REDIS_URL` (default `redis://localhost:6379`): the node dies in the
 * program's third call, once a snapshot is stored, and [LocalSupervisor] runs the session again. The second attempt
 * resumes the agent graph from its checkpoint and the program from its snapshot in Redis, and the journal answers the
 * rest. Prints each attempt's report, then the run's keys and journal as Redis holds them.
 *
 * The node "dies" in this process, so `Persistence` keeps its checkpoints in memory; across processes they need
 * storage every node can reach, as the journal does.
 *
 * Exits explicitly once done: the code-mode runtime's native threads attach to the JVM as non-daemon threads, and
 * would keep it running.
 */
suspend fun main() {
    runDemo()
    exitProcess(0)
}

private suspend fun runDemo() {
    val url = System.getenv("REDIS_URL") ?: "redis://localhost:6379"
    val client = RedisClient.create(url)
    try {
        client.connect(ByteArrayCodec.INSTANCE).use { connection ->
            val session = "demo-${System.currentTimeMillis()}"
            val runId = "$session:$RUN_CODE_CALL_ID"
            val journal = RedisJournalStore(connection, KEY_PREFIX)
            val snapshots = WatchedSnapshotStore(RedisSnapshotStore(connection, KEY_PREFIX))
            val steps = Steps(crashAt = "c", beforeCrash = { snapshots.stored.first { it >= 2 } })
            val reports = ConcurrentLinkedQueue<ProgramRunReport>()
            val agent = SpellingAgent(journal, snapshots, InMemoryPersistenceStorageProvider(), steps) { reports += it }

            println("Session $session, on $url")
            val answer = LocalSupervisor().run(agent.supervised, session, QUESTION)

            reports.forEachIndexed { i, report -> println("Attempt ${i + 1}: ${report.describe()}") }
            println("Tool calls, across attempts: ${steps.calls}")
            println("Answer: $answer")
            println()
            println("In Redis:")
            client.connect(StringCodec.UTF8).use { strings ->
                strings
                    .sync()
                    .keys("$KEY_PREFIX{$runId}:*")
                    .sorted()
                    .forEach { println("  $it (${strings.sync().type(it)})") }
            }
            val stored = checkNotNull(journal.read(runId))
            println("  epoch ${stored.epoch}, output ${stored.output ?: "none"}")
            stored.records.forEach {
                println("  seq ${it.seq}: call ${it.callId} ${it.tool}(${it.argsJson}) = ${it.result}")
            }
        }
    } finally {
        client.shutdown()
    }
}

private fun ProgramRunReport.describe(): String =
    buildString {
        append("epoch ${epoch ?: "none"}")
        resumedFromSnapshot?.let { append(", resumed from the snapshot after $it results") }
        append(", $replayedCalls calls replayed from the journal, $liveCalls run live")
        failure?.let { append(", then failed: $it") }
    }
