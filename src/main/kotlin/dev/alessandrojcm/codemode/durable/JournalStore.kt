package dev.alessandrojcm.codemode.durable

/**
 * Where the journals of durable program runs live. Implement it to keep journals in your own storage (DynamoDB,
 * Redis, Postgres, …); [InMemoryJournalStore] keeps them in memory. `JournalStoreContract` in this library's test
 * fixtures checks an implementation against this contract, and `JournalStoreNodesContract` checks two instances on
 * one backend racing each other, as nodes do.
 *
 * A store only keeps journals and fences owners. Replay, sequencing and recovery live in the library: the store never
 * interprets a record, assigns a `seq` or decides what to replay.
 *
 * ## Capability
 *
 * The only capability a store needs is a **conditional write on the epoch**: an append or finish succeeds only while
 * the epoch it carries is the run's current one, checked and written atomically, and [acquire] raises the epoch
 * atomically.
 * DynamoDB does this with a `ConditionExpression` (in a transaction with the record's put), Postgres with
 * `UPDATE … WHERE epoch = ?` in the transaction that inserts the record, Redis with a script.
 *
 * ## Invariants
 *
 * For each run id, until [delete] removes its journal:
 * - The [header][JournalHeader], every field of it including a `null` [JournalHeader.codeModeTool], is written by the
 *   first [acquire] and never changes.
 * - The epoch only increases. A run with no journal is at epoch 0, so its first [acquire] returns 1, or an explicit
 *   epoch of at least 1. Every [acquire] returns a new epoch, greater than every epoch returned before for the run, so
 *   two owners never hold the same epoch. Epochs are positive [Long]s: an acquire past [Long.MAX_VALUE] fails with the
 *   store's own error and changes nothing.
 * - Records are appended, never changed or removed, and are returned in the order they were appended. The library
 *   appends `seq` `0, 1, 2, …` in that order; a store may rely on it, for example to use `seq` as a sort key. A journal
 *   holds each `seq` and each `callId` at most once: the store rejects a record that repeats either.
 * - Once finished, a journal never changes again, apart from the epoch [acquire] still raises.
 *
 * [delete] removes a finished journal entirely, and the run id is then as if it was never acquired: a later [acquire]
 * starts it again at epoch 1, with the header it brings. Only finished runs can be deleted, so every owner of the run
 * has been fenced out by the time it is; see [DurableRuns] for the operations built on [runIds], [delete] and
 * [deleteFinished].
 *
 * ## Durability and ordering
 *
 * [acquire], [append], [finish] and [delete] return only once their write is durable. The library releases a tool
 * result to the program only after its append returns, and a crash right after must not lose it. An acquire's epoch
 * must be durable too: if a crash lost it, a later acquire could hand out the same epoch again, and two owners would
 * hold it. A [read] or [acquire] that starts after a write returned sees it. Calls for different run ids are
 * independent. Calls for one run id may come from several threads, processes or nodes at once; the store serializes
 * them per run, [delete] included: an acquire racing a delete either sees the finished journal, which the delete then
 * removes, or comes after it and starts the run again; an append or finish racing it is fenced out, as for any
 * finished run, or comes after it and fails as for a run never acquired.
 *
 * [runIds] and [deleteFinished] may walk the runs one by one rather than at one instant: a run that has a journal for
 * the whole call is listed (or considered), and one created or deleted during it may or may not be.
 *
 * ## Threads
 *
 * Each call resumes its caller on the caller's dispatcher. A caller with no dispatcher of its own (`suspend fun
 * main`, `Dispatchers.Unconfined`) must not be resumed on a thread the store's client needs, such as an I/O event
 * loop, where whatever the caller does next would hold up the store.
 *
 * ## Errors
 *
 * - [FencedOutException] from [append] or [finish] when the epoch is not the run's current one, or the run has
 *   finished, and from [acquire] when an explicit epoch is not greater than the current one. Nothing is written.
 * - [IllegalStateException], and never its subclass [FencedOutException], from [append] for a run id that was never
 *   acquired or a `seq` or `callId` already in the journal, from [finish] for a run id that was never acquired, and
 *   from [delete] for a run that hasn't finished. Nothing is written.
 * - Anything else (I/O, timeouts) propagates as the store's own exception. The library then abandons the program run
 *   without releasing the result whose write failed; a later acquire replays the journal as stored. A store whose
 *   failed write may still have happened (a timeout after commit) is safe: the record is either in the journal, and is
 *   replayed, or not, and its call runs again.
 *
 * Implementations must be safe to call from several coroutines at once.
 */
public interface JournalStore {
    /**
     * Takes ownership of [header]'s run: creates its journal with [header] and epoch 1 if it has none, otherwise raises
     * its epoch, keeping the stored header. Returns the journal as it is now, with the new epoch, the records appended
     * so far and the output if the run has finished. Returns once the new epoch is durable.
     *
     * With [epoch] `null` the new epoch is the current one plus 1 (1 for a new run). A supervisor that numbers its
     * attempts itself, such as a Temporal activity's attempt number, passes that number instead: it must be greater
     * than the current epoch (0 for a run with no journal, so 0 and negative epochs are always refused), otherwise
     * this throws [FencedOutException] and changes nothing.
     *
     * The returned header may differ from [header]: the library checks it, not the store.
     */
    public suspend fun acquire(
        header: JournalHeader,
        epoch: Long?,
    ): Journal

    /**
     * Appends [record] to [runId]'s journal if [epoch] is still the run's current epoch and the run has not finished;
     * otherwise throws [FencedOutException]. Returns once the record is durable.
     */
    public suspend fun append(
        runId: String,
        epoch: Long,
        record: JournalRecord,
    )

    /**
     * Records [output], the run's final output, and closes [runId]'s journal, if [epoch] is still the run's current
     * epoch and the run has not finished; otherwise throws [FencedOutException]. Returns once the output is durable.
     */
    public suspend fun finish(
        runId: String,
        epoch: Long,
        output: String,
    )

    /** [runId]'s journal as it is now, or `null` if the run was never acquired. Changes nothing. */
    public suspend fun read(runId: String): Journal?

    /**
     * The ids of the runs that have a journal and whose id starts with [prefix], compared character by character
     * (no character is a wildcard), each once, in any order; every run's for an empty [prefix]. Changes nothing.
     *
     * [DurableRuns.runId] makes a session's run ids start with [DurableRuns.runIdPrefix]. The default throws
     * [UnsupportedOperationException], so that a store written before this method compiles; such a store can't be
     * inspected or cleaned up with [DurableRuns].
     */
    public suspend fun runIds(prefix: String): List<String> =
        throw UnsupportedOperationException("${this::class.java.name} can't list runs")

    /**
     * Removes [runId]'s journal, header and records, if the run has finished. Returns `true` if it removed it, and
     * `false` if the run has no journal. Throws [IllegalStateException], removing nothing, if the run hasn't finished:
     * its owner may still be writing to it. Returns once the removal is durable.
     *
     * The default throws [UnsupportedOperationException], so that a store written before this method compiles.
     */
    public suspend fun delete(runId: String): Boolean =
        throw UnsupportedOperationException("${this::class.java.name} can't delete runs")

    /**
     * Deletes, as [delete] does, every finished run whose id starts with [prefix] (as for [runIds]) and whose header's
     * [startEpochMs][JournalHeader.startEpochMs] is less than [startedBeforeEpochMs], and returns their ids. Runs that
     * haven't finished are kept.
     *
     * The default lists the runs with [runIds], reads each and deletes those that qualify, which reads every journal
     * in full; a store that can select the runs by their state and start time, as an SQL `DELETE … RETURNING` does,
     * should override it.
     */
    public suspend fun deleteFinished(
        prefix: String,
        startedBeforeEpochMs: Long,
    ): List<String> =
        runIds(prefix).filter { runId ->
            val journal = read(runId)
            journal != null &&
                journal.output != null &&
                journal.header.startEpochMs < startedBeforeEpochMs &&
                delete(runId)
        }
}
