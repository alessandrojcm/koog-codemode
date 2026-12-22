package dev.alessandrojcm.codemode.durable

import kotlin.time.Instant

/**
 * A [JournalStore] in this process's memory: program runs survive a crashed or cancelled run within the process, with
 * no other infrastructure, and are lost with the process. Give every agent instance that may recover a session the
 * same instance. It keeps every journal until [delete] removes it; [DurableRuns.deleteFinishedBefore] removes the
 * finished ones in bulk.
 */
public class InMemoryJournalStore : JournalStore {
    /**
     * A run's journal, appended to in place: copying its calls for each append would make a run's appends quadratic.
     * Guarded by [lock]; callers get a [snapshot].
     */
    private class StoredJournal(
        val header: JournalHeader,
    ) {
        var epoch = 0L
        var programResultJson: String? = null
        private val calls = mutableListOf<RecordedCall>()
        private val deliveryIndexes = mutableSetOf<Long>()
        private val callIndexes = mutableSetOf<Long>()

        fun append(call: RecordedCall) {
            check(call.deliveryIndex !in deliveryIndexes) {
                "Program run ${header.runId} already has a record with seq ${call.deliveryIndex}"
            }
            check(callIndexes.add(call.callIndex)) {
                "Program run ${header.runId} already has a record of call ${call.callIndex}"
            }
            val _ = deliveryIndexes.add(call.deliveryIndex)
            calls += call
        }

        fun snapshot(): Journal = Journal(header, epoch, calls.toList(), programResultJson)
    }

    private val journals = mutableMapOf<String, StoredJournal>()
    private val lock = Any()

    override suspend fun claim(
        header: JournalHeader,
        epoch: Long?,
    ): Journal =
        synchronized(lock) {
            val current = journals[header.runId]
            val currentEpoch = current?.epoch ?: 0
            val next = epoch ?: currentEpoch.inc()
            if (next <= currentEpoch) {
                throw FencedOutException(header.runId, next, "the run is already at epoch $currentEpoch")
            }
            val claimed = current ?: StoredJournal(header).also { journals[header.runId] = it }
            claimed.epoch = next
            claimed.snapshot()
        }

    override suspend fun recordCall(
        runId: String,
        epoch: Long,
        call: RecordedCall,
    ): Unit =
        synchronized(lock) {
            owned(runId, epoch).append(call)
        }

    override suspend fun complete(
        runId: String,
        epoch: Long,
        programResultJson: String,
    ): Unit =
        synchronized(lock) {
            owned(runId, epoch).programResultJson = programResultJson
        }

    override suspend fun read(runId: String): Journal? = synchronized(lock) { journals[runId]?.snapshot() }

    override suspend fun listRunIds(prefix: String): List<String> =
        synchronized(lock) { journals.keys.filter { it.startsWith(prefix) } }

    override suspend fun delete(runId: String): Boolean =
        synchronized(lock) {
            val journal = journals[runId] ?: return false
            val _ =
                checkNotNull(journal.programResultJson) {
                    "Program run $runId has not finished; abandon it before deleting it"
                }
            val _ = journals.remove(runId)
            true
        }

    override suspend fun deleteFinishedBefore(
        prefix: String,
        startedBefore: Instant,
    ): List<String> =
        synchronized(lock) {
            val deleted =
                journals.values
                    .filter { journal ->
                        journal.header.runId.startsWith(prefix) &&
                            journal.programResultJson != null &&
                            journal.header.startedAt < startedBefore
                    }.map { it.header.runId }
            val _ = journals.keys.removeAll(deleted.toSet())
            deleted
        }

    /** [runId]'s journal, if [epoch] may still write to it. */
    private fun owned(
        runId: String,
        epoch: Long,
    ): StoredJournal {
        val journal = checkNotNull(journals[runId]) { "Program run $runId was never claimed" }
        if (journal.epoch != epoch) {
            throw FencedOutException(runId, epoch, "the run is at epoch ${journal.epoch}")
        }
        if (journal.programResultJson != null) {
            throw FencedOutException(runId, epoch, "the run has finished")
        }
        return journal
    }
}
