package dev.alessandrojcm.journal.postgres

import ai.koog.agents.features.eventHandler.feature.handleEvents
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.supervision.SupervisedSessionFailedException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

/** The database `docker-compose.yml` starts. */
private const val DEFAULT_JDBC_URL = "jdbc:postgresql://localhost:55432/codemode?user=codemode&password=codemode"

private const val DEFAULT_SESSION = "invoices-2026-12"

/** The node that dies mid-program. */
const val NODE_A: String = "A"

/** The node that recovers the session. */
const val NODE_B: String = "B"

/** The `charge` execution node A dies in: its fourth, for edsger. */
const val CRASH_AT_CHARGE: Int = 4

/**
 * How many results, at least, the snapshot node A waits for before dying covers. The run is asked for a snapshot once
 * two results are in, and stops for it at its next step, so the snapshot may cover the third as well.
 */
const val SNAPSHOT_BEFORE_CRASH: Long = 2

/** Node A's exit code when it dies: the one a process killed with SIGKILL reports. */
const val NODE_DIED_EXIT_CODE: Int = 137

/** Exit code of a node whose session failed. */
private const val SESSION_FAILED_EXIT_CODE = 1

/** How long node A waits for its snapshot to be stored before dying anyway. */
private val SNAPSHOT_WAIT = 10.seconds

private const val USAGE = "Usage: <A|B> [--session=<id>] [--jdbc-url=<url with user and password>]"

/**
 * Runs one node of the example. Node A starts the session and dies in its fourth charge; node B, started afterwards
 * with the same session id, recovers it. Both share PostgreSQL at `--jdbc-url`.
 */
suspend fun main(args: Array<String>) {
    val node = args.firstOrNull()?.uppercase()
    require(node == NODE_A || node == NODE_B) { USAGE }
    val options =
        args.drop(1).associate { arg ->
            val (name, value) = arg.removePrefix("--").split("=", limit = 2).also { require(it.size == 2) { USAGE } }
            name to value
        }
    require(options.keys.all { it == "session" || it == "jdbc-url" }) { USAGE }
    val session = options["session"] ?: DEFAULT_SESSION
    val jdbcUrl = options["jdbc-url"] ?: DEFAULT_JDBC_URL

    val exitCode =
        HikariDataSource(HikariConfig().apply { this.jdbcUrl = jdbcUrl }).use { pool ->
            try {
                runNode(node, session, SharedStorage.open(pool, node))
                0
            } catch (failure: SupervisedSessionFailedException) {
                println("Session $session failed: ${failure.cause ?: failure}")
                SESSION_FAILED_EXIT_CODE
            }
        }
    // Threads the native library attached to the JVM are not daemons, so the JVM would outlive main without this.
    exitProcess(exitCode)
}

private suspend fun runNode(
    node: String,
    session: String,
    storage: SharedStorage,
) {
    val runId = "$session:$RUN_CODE_CALL_ID"
    println("Node $node, session $session")
    println("  journal of $runId: ${describe(storage.journal.read(runId))}")
    println("  ledger: ${storage.ledger.charges().size} charges")

    val executions = AtomicInteger()
    val charge =
        ChargeTool(storage.ledger) { outcome ->
            val charge = outcome.charge
            val what = if (outcome.duplicate) "already charged by node ${charge.chargedBy}, same receipt" else "charged"
            println(
                "  charge ${charge.customer} ${charge.cents} -> ${charge.receipt} " +
                    "($what; key ${charge.idempotencyKey})",
            )
            if (node == NODE_A && executions.incrementAndGet() == CRASH_AT_CHARGE) {
                val snapshot =
                    withTimeoutOrNull(SNAPSHOT_WAIT) { storage.snapshots.stored.first { it >= SNAPSHOT_BEFORE_CRASH } }
                println("  snapshot stored after ${snapshot ?: "no"} results")
                println("  node A dies (exit $NODE_DIED_EXIT_CODE) before the program gets ${charge.receipt}")
                exitProcess(NODE_DIED_EXIT_CODE)
            }
        }
    val llmCalls = AtomicInteger()
    val billing =
        BillingNode(
            charge,
            storage,
            installFeatures = { handleEvents { onLLMCallStarting { val _ = llmCalls.incrementAndGet() } } },
            programRuns = { println("  ${describe(it)}") },
        )

    val answer = LocalSupervisor().run(billing.supervised, session, REQUEST)

    println("< $answer")
    println("LLM calls on node $node: $llmCalls")
    println("Ledger:")
    storage.ledger.charges().forEach {
        println(
            "  ${it.receipt}: ${it.customer} ${it.cents}, charged by node ${it.chargedBy} (key ${it.idempotencyKey})",
        )
    }
}

private fun describe(journal: Journal?): String =
    when {
        journal == null -> "none"
        journal.output != null -> "epoch ${journal.epoch}, ${journal.records.size} records, finished"
        else -> "epoch ${journal.epoch}, ${journal.records.size} records, unfinished"
    }

private fun describe(report: ProgramRunReport): String =
    buildString {
        append("program run ${report.runId}, epoch ${report.epoch ?: "none"}: ")
        report.resumedFromSnapshot?.let { append("resumed from the snapshot after $it results; ") }
        append("replayed ${report.replayedCalls} from the journal, ran ${report.liveCalls} live")
        if (report.returnedRecordedOutput) append("; returned the recorded output")
        report.failure?.let { append("; stopped: ${it.javaClass.simpleName}: ${it.message.orEmpty()}") }
    }
