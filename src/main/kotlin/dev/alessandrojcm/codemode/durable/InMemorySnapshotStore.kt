package dev.alessandrojcm.codemode.durable

/**
 * A [SnapshotStore] in this process's memory: a recovery within the process resumes from the last snapshot instead of
 * replaying the whole journal, and snapshots are lost with the process. It keeps one snapshot per run and build, the
 * one with the most delivered results, and of those the first put.
 */
public class InMemorySnapshotStore : SnapshotStore {
    private val snapshots = mutableMapOf<Pair<String, String>, ProgramSnapshot>()
    private val lock = Any()

    override suspend fun put(snapshot: ProgramSnapshot): Unit =
        synchronized(lock) {
            val key = snapshot.runId to snapshot.build
            val kept = snapshots[key]
            if (kept == null || kept.delivered < snapshot.delivered) {
                snapshots[key] = snapshot
            }
        }

    override suspend fun latest(
        runId: String,
        build: String,
    ): ProgramSnapshot? = synchronized(lock) { snapshots[runId to build] }

    override suspend fun delete(runId: String) {
        synchronized(lock) {
            val _ = snapshots.keys.removeAll { (snapshotRunId, _) -> snapshotRunId == runId }
        }
    }
}
