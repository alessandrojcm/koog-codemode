package dev.alessandrojcm.codemode.durable

import dev.alessandrojcm.codemode.ffi.DurableOptions
import dev.alessandrojcm.codemode.ffi.ResumePoint
import dev.alessandrojcm.codemode.ffi.RunStart
import dev.alessandrojcm.codemode.ffi.SnapshotSink
import dev.alessandrojcm.codemode.ffi.snapshotBuild
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException

private val logger = KotlinLogging.logger {}

/**
 * The psychoscript build this library's snapshots are pinned to, as [ProgramSnapshot.build]: only a library with the
 * same build resumes them.
 */
internal val SNAPSHOT_BUILD: String by lazy { snapshotBuild() }

/**
 * The snapshots of one durable program run this process owns (ADR 0003): where they go, how often they are taken, and
 * the one its recovery starts from.
 *
 * Snapshots only save time. Every store failure is logged and the run carries on: a failed [SnapshotStore.latest]
 * recovers by replaying the whole journal, a failed [SnapshotStore.put] keeps the previous snapshot, and a failed
 * [SnapshotStore.delete] leaves the snapshots of a finished run behind.
 */
internal class Snapshotting private constructor(
    private val runId: String,
    private val store: SnapshotStore,
    private val every: Int,
    /** The snapshot to resume from: written by this build, covering no more results than the journal holds. */
    val resumeFrom: ProgramSnapshot?,
) {
    /** What the native run needs, for a run whose journal held [journaled] records when it was acquired. */
    fun options(journaled: Long): DurableOptions =
        DurableOptions(
            journaled.toULong(),
            every.toULong(),
            resumeFrom?.let { ResumePoint(it.delivered.toULong(), it.bytes) },
        )

    /**
     * Runs [block] with a sink that puts each snapshot it is given into the store, in the background and in order,
     * dropping one that a newer snapshot overtakes before its put starts. [journaled] is how many results are journaled
     * now: a snapshot claiming more is a bug and is dropped. Returns once the last put has ended, so that a later
     * [deleteAll] can't be overtaken by a put.
     */
    suspend fun <T> writing(
        journaled: () -> Long,
        block: suspend (SnapshotSink) -> T,
    ): T =
        coroutineScope {
            val pending = Channel<ProgramSnapshot>(Channel.CONFLATED)
            val _ =
                launch {
                    for (snapshot in pending) {
                        val _ = logFailure("save a snapshot of program run $runId") { store.put(snapshot) }
                    }
                }
            val sink =
                object : SnapshotSink {
                    override fun save(
                        delivered: ULong,
                        bytes: ByteArray,
                    ) {
                        val covered = delivered.toLong()
                        if (covered > journaled()) {
                            logger.error {
                                "Program run $runId: a snapshot covers $covered results, more than are journaled"
                            }
                        } else {
                            val _ = pending.trySend(ProgramSnapshot(runId, SNAPSHOT_BUILD, covered, bytes))
                        }
                    }
                }
            try {
                block(sink)
            } finally {
                val _ = pending.close()
            }
        }

    /** Logs how the run started, if it could not use [resumeFrom]. */
    fun started(start: RunStart) {
        if (start is RunStart.SnapshotRejected) {
            logger.warn { "Program run $runId replays its journal from the start: its snapshot ${start.reason}" }
        }
    }

    /** Removes the run's snapshots, once it has finished. */
    suspend fun deleteAll() {
        val _ = logFailure("delete the snapshots of finished program run $runId") { store.delete(runId) }
    }

    companion object {
        /** The snapshots of [durable]'s run, which has just been acquired with [journal]; `null` without a store. */
        suspend fun of(
            durable: DurableProgramRun,
            journal: Journal,
        ): Snapshotting? {
            val store = durable.snapshots ?: return null
            // A snapshot covers at least one result, so a run with an empty journal has none worth reading.
            val latest =
                if (journal.records.isEmpty()) {
                    null
                } else {
                    logFailure("read the latest snapshot of program run ${durable.runId}") {
                        store.latest(durable.runId, SNAPSHOT_BUILD)
                    }
                }
            return Snapshotting(durable.runId, store, durable.snapshotEvery, latest?.takeIf { it.fits(journal) })
        }

        /** Whether this snapshot can stand for the start of [journal]'s replay. */
        private fun ProgramSnapshot.fits(journal: Journal): Boolean {
            val problem =
                when {
                    runId != journal.header.runId -> "belongs to program run $runId"
                    build != SNAPSHOT_BUILD -> "was written by psychoscript build $build, not $SNAPSHOT_BUILD"
                    delivered <= 0 -> "covers no results"
                    delivered > journal.records.size -> "covers $delivered results, more than the journal holds"
                    else -> return true
                }
            logger.warn {
                "Program run ${journal.header.runId} replays its journal from the start: its snapshot $problem"
            }
            return false
        }
    }
}

/** Runs [block], logging its failure instead of throwing it, apart from cancellation: for snapshot store calls. */
private suspend fun <T> logFailure(
    what: String,
    block: suspend () -> T,
): T? =
    try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (storeFailure: Exception) {
        logger.warn(storeFailure) { "Could not $what; the run carries on" }
        null
    }
