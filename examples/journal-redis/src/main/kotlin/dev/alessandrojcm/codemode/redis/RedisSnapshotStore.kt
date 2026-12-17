package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.SnapshotStore
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await

/**
 * A [SnapshotStore] in Redis, through Lettuce: one hash per program run, `<prefix>{<runId>}:snapshots`, holding the
 * snapshot with the most delivered results for each build as two fields, `delivered:<build>` and `bytes:<build>`.
 *
 * Snapshots need no fencing, so this store has none. [put] is a Lua script that compares the delivered counts and
 * writes both fields only if the new snapshot has more, atomically, so concurrent puts from any number of nodes leave
 * the one with the most delivered results; of two with as many, the stored one stays. [latest] reads both fields with
 * one `HMGET`, and [delete] removes the hash, every build at once, with one `DEL`. Puts don't wait for persistence or
 * replication: a lost snapshot only costs a longer replay, and the library ignores a snapshot that covers more than
 * the journal holds.
 *
 * Redis's and Lettuce's failures propagate as Lettuce's `RedisException`s; the library treats a failed snapshot
 * operation as a missed speed-up. A Redis string holds up to 512 MB, the largest snapshot this store can keep. The
 * keys sit in the same hash slot as the run's journal keys, and calls hand their caller back on [dispatcher], as
 * [RedisJournalStore]'s do.
 *
 * @param connection a connection with [ByteArrayCodec][io.lettuce.core.codec.ByteArrayCodec]; it may be the journal
 *   store's. The store doesn't close it.
 * @param keyPrefix the prefix of every key, without braces.
 * @param dispatcher where callers resume once Redis has replied.
 */
public class RedisSnapshotStore(
    connection: StatefulRedisConnection<ByteArray, ByteArray>,
    keyPrefix: String = RedisJournalStore.DEFAULT_KEY_PREFIX,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : SnapshotStore {
    private val commands = connection.async()
    private val keys = RedisKeys(keyPrefix)

    override suspend fun put(snapshot: ProgramSnapshot): Unit = offEventLoop(dispatcher) { store(snapshot) }

    override suspend fun latest(
        runId: String,
        build: String,
    ): ProgramSnapshot? = offEventLoop(dispatcher) { read(runId, build) }

    override suspend fun delete(runId: String): Unit =
        offEventLoop(dispatcher) {
            val _ = commands.del(keys.snapshots(runId)).await()
        }

    private suspend fun store(snapshot: ProgramSnapshot) {
        require(snapshot.delivered >= 0) { "A snapshot can't have delivered ${snapshot.delivered} results" }
        val _ =
            RedisScript.SNAPSHOT_PUT.run<Long>(
                commands,
                ScriptOutputType.INTEGER,
                arrayOf(keys.snapshots(snapshot.runId)),
                snapshot.build.bytes(),
                snapshot.delivered.toString().bytes(),
                snapshot.bytes,
            )
    }

    private suspend fun read(
        runId: String,
        build: String,
    ): ProgramSnapshot? {
        val (delivered, bytes) =
            commands.hmget(keys.snapshots(runId), "delivered:$build".bytes(), "bytes:$build".bytes()).await()
        return if (delivered.hasValue() && bytes.hasValue()) {
            ProgramSnapshot(runId, build, delivered.value.decodeToString().toLong(), bytes.value)
        } else {
            null
        }
    }
}
