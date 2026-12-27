package dev.alessandrojcm.codemode.durable

/**
 * A saved VM state of a durable program run (ADR 0003): only an accelerator, letting a recovery skip replaying the
 * first [delivered] results. The journal stays the source of truth.
 *
 * @property runId the program run.
 * @property build the psychoscript build that wrote [bytes]; only a process built from the same build can resume it.
 *   This library writes and asks for [currentBuild].
 * @property delivered how many results, delivery indexes `0` to `delivered - 1`, the program had received when it was
 *   saved.
 * @property bytes the snapshot. Treat it like code: an edited snapshot controls the resumed run.
 */
public class ProgramSnapshot(
    public val runId: String,
    public val build: String,
    public val delivered: Long,
    public val bytes: ByteArray,
) {
    public companion object {
        /**
         * The build id of this library's psychoscript: the [build] of every snapshot it saves, and the one it passes
         * to [SnapshotStore.latest]. A store's tests can use it to put and read snapshots as the library does.
         */
        public val currentBuild: String get() = SNAPSHOT_BUILD
    }
}

/**
 * Where snapshots of durable program runs live. Implement it to keep them in your own storage (S3, a database, …);
 * [InMemorySnapshotStore] keeps them in memory, and `SnapshotStoreContract` in this library's test fixtures checks an
 * implementation against this contract.
 *
 * Snapshots need no fencing: a run only saves a snapshot after every result it covers is journaled, so a snapshot from
 * an owner that has since been fenced out still covers a prefix of the journal. A recovering node uses
 * [latest] only if its build matches and the journal holds at least [ProgramSnapshot.delivered] records; otherwise it
 * ignores the snapshot and replays.
 *
 * Errors: a failed [put] or [delete] is logged and the run carries on, since snapshots only save time; a failed
 * [latest] makes the recovery replay from the journal.
 *
 * Implementations must be safe to call from several coroutines, processes and nodes at once.
 */
public interface SnapshotStore {
    /**
     * Saves [snapshot] if the store holds no snapshot of the same run and build with as many delivered results or more,
     * replacing the one it holds. A snapshot with as many delivered results as the stored one leaves the stored one in
     * place, so the first of two such puts wins; either would do, since both resume the run at the same point.
     */
    public suspend fun put(snapshot: ProgramSnapshot)

    /** The snapshot of [runId] written by [build] with the most delivered results, or `null` if there is none. */
    public suspend fun latest(
        runId: String,
        build: String,
    ): ProgramSnapshot?

    /** Removes every snapshot of [runId], for every build. Called once the run has finished. */
    public suspend fun delete(runId: String)
}
