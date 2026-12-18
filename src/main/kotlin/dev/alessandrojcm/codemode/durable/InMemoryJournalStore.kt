package dev.alessandrojcm.codemode.durable

import kotlin.time.Instant

/**
 * A [JournalStore] in this process's memory: program runs survive a crashed or cancelled run within the process, with
 * no other infrastructure, and are lost with the process. Give every agent instance that may recover a session the
 * same instance. It keeps every journal until [delete] removes it; [DurableRuns.deleteFinishedBefore] removes the
 * finished ones in bulk.
 */
public class InMemoryJournalStore : JournalStore {
    private val journals = mutableMapOf<String, Journal>()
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
            val claimed = current?.copy(epoch = next) ?: Journal(header, next, emptyList(), programResultJson = null)
            journals[header.runId] = claimed
            claimed
        }

    override suspend fun recordCall(
        runId: String,
        epoch: Long,
        call: RecordedCall,
    ): Unit =
        synchronized(lock) {
            val journal = owned(runId, epoch)
            check(journal.calls.none { it.deliveryIndex == call.deliveryIndex }) {
                "Program run $runId already has a record with seq ${call.deliveryIndex}"
            }
            check(journal.calls.none { it.callIndex == call.callIndex }) {
                "Program run $runId already has a record of call ${call.callIndex}"
            }
            journals[runId] = journal.copy(calls = journal.calls + call)
        }

    override suspend fun complete(
        runId: String,
        epoch: Long,
        programResultJson: String,
    ): Unit =
        synchronized(lock) {
            journals[runId] = owned(runId, epoch).copy(programResultJson = programResultJson)
        }

    override suspend fun read(runId: String): Journal? = synchronized(lock) { journals[runId] }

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
    ): Journal {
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
