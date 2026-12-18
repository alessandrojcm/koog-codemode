package dev.alessandrojcm.codemode.durable

/**
 * A [JournalStore] in this process's memory: program runs survive a crashed or cancelled run within the process, with
 * no other infrastructure, and are lost with the process. Give every agent instance that may recover a session the
 * same instance. It keeps every journal until [delete] removes it; [DurableRuns.deleteFinished] removes the finished
 * ones in bulk.
 */
public class InMemoryJournalStore : JournalStore {
    private val journals = mutableMapOf<String, Journal>()
    private val lock = Any()

    override suspend fun acquire(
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
            val acquired = current?.copy(epoch = next) ?: Journal(header, next, emptyList(), output = null)
            journals[header.runId] = acquired
            acquired
        }

    override suspend fun append(
        runId: String,
        epoch: Long,
        record: JournalRecord,
    ): Unit =
        synchronized(lock) {
            val journal = owned(runId, epoch)
            check(journal.records.none { it.seq == record.seq }) {
                "Program run $runId already has a record with seq ${record.seq}"
            }
            check(journal.records.none { it.callId == record.callId }) {
                "Program run $runId already has a record of call ${record.callId}"
            }
            journals[runId] = journal.copy(records = journal.records + record)
        }

    override suspend fun finish(
        runId: String,
        epoch: Long,
        output: String,
    ): Unit =
        synchronized(lock) {
            journals[runId] = owned(runId, epoch).copy(output = output)
        }

    override suspend fun read(runId: String): Journal? = synchronized(lock) { journals[runId] }

    override suspend fun runIds(prefix: String): List<String> =
        synchronized(lock) { journals.keys.filter { it.startsWith(prefix) } }

    override suspend fun delete(runId: String): Boolean =
        synchronized(lock) {
            val journal = journals[runId] ?: return false
            val _ =
                checkNotNull(journal.output) { "Program run $runId has not finished; abandon it before deleting it" }
            val _ = journals.remove(runId)
            true
        }

    override suspend fun deleteFinished(
        prefix: String,
        startedBeforeEpochMs: Long,
    ): List<String> =
        synchronized(lock) {
            val deleted =
                journals.values
                    .filter { journal ->
                        journal.header.runId.startsWith(prefix) &&
                            journal.output != null &&
                            journal.header.startEpochMs < startedBeforeEpochMs
                    }.map { it.header.runId }
            val _ = journals.keys.removeAll(deleted.toSet())
            deleted
        }

    /** [runId]'s journal, if [epoch] may still write to it. */
    private fun owned(
        runId: String,
        epoch: Long,
    ): Journal {
        val journal = checkNotNull(journals[runId]) { "Program run $runId was never acquired" }
        if (journal.epoch != epoch) {
            throw FencedOutException(runId, epoch, "the run is at epoch ${journal.epoch}")
        }
        if (journal.output != null) {
            throw FencedOutException(runId, epoch, "the run has finished")
        }
        return journal
    }
}
