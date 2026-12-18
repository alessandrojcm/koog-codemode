package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.RecordedCall
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.future.await
import kotlin.time.Instant

/**
 * A [JournalStore] in Redis, through Lettuce: the journals of durable program runs, shared by every node whose store
 * points at the same Redis and [keyPrefix]. It meets the whole `JournalStore` contract, including calls for one run id
 * from several processes at once.
 *
 * ```kotlin
 * val connection = RedisClient.create("redis://localhost:6379").connect(ByteArrayCodec.INSTANCE)
 * installDurableCodeMode(
 *     DurableStorage(RedisJournalStore(connection), checkpointsEveryNodeCanRead, RedisSnapshotStore(connection)),
 * )
 * ```
 *
 * ## Keys
 *
 * Each run has a hash `<prefix>{<runId>}:run` (header, epoch, output), a list `<prefix>{<runId>}:records` (the
 * records in append order, as JSON) and a hash `<prefix>{<runId>}:index` (`seq:<seq>` and `call:<callId>`, which make
 * both unique). Keys never expire. Run Redis with `maxmemory-policy noeviction`: an evicted run would lose its records
 * and reset its epoch, and a stale owner could then write again.
 *
 * ## Fencing and atomicity
 *
 * Every operation is one Lua script, which Redis runs atomically: no other command runs while it does, so the epoch
 * check and the write it guards can't be separated.
 * - [claim] raises the epoch (`HINCRBY`) or sets an explicit one only if it is greater, creates the header if the run
 *   is new, and returns the header, epoch, output and records it then holds.
 * - [recordCall] checks that the epoch is current, the run unfinished, and the seq and call id new, then writes the
 *   index and pushes the record.
 * - [complete] checks the epoch and that the run is unfinished, then sets the output.
 * - [read] returns the same view as [claim], from one script, so it is one consistent snapshot.
 * - [delete] checks that the run has finished, then deletes its three keys.
 *
 * [listRunIds] walks the keyspace with `SCAN`, matching the run hashes of the prefix, so it visits every key in the
 * database: it is for operators, not for a hot path. `SCAN` is not atomic: a run that exists throughout is listed,
 * and one created or deleted while it scans may or may not be, as the contract allows. [deleteFinishedBefore] lists the
 * runs that way, then runs the delete script on each with the cutoff, so it deletes a run only if, at that moment, it
 * has finished and started before the cutoff; it reads no records.
 *
 * The store takes a [StatefulRedisConnection], to a standalone server or a Sentinel-managed primary: it does not run
 * on Redis Cluster. Each script touches one run's keys, which share a hash slot, but `SCAN` on a cluster connection
 * would visit one node only.
 *
 * Every check comes before the script's first write, because Redis doesn't roll back a script that fails half-way;
 * the scripts also check the keys' types first, so a key holding something else fails the script before it writes.
 * Each script is declared with a `#!lua` shebang, so a server out of memory refuses a writing script before running
 * it, instead of failing it at its first write.
 *
 * Scripts rather than `MULTI` and `WATCH`: a Lettuce connection is shared by every coroutine that uses it, and
 * `MULTI` and `WATCH` are state of the connection, so concurrent operations would mix their transactions. A script
 * also needs no optimistic retry loop when nodes race over a run, and takes one round trip. Scripts run by `EVALSHA`,
 * falling back to `EVAL` when the server doesn't have them cached.
 *
 * ## Durability
 *
 * By default a write returns once the primary has applied it, which is durable only if Redis is configured so
 * (`appendonly yes`, `appendfsync always`); [RedisDurability] explains the trade-offs. With [durability]
 * [RedisDurability.Fsynced] or [RedisDurability.Replicated], each `claim`, `recordCall`, `complete` and `delete` then
 * waits with `WAITAOF` or `WAIT`. Those commands block the connection until they return, holding up every command
 * queued behind them on it, so give a store that waits a connection of its own.
 *
 * ## Threads
 *
 * Nothing blocks: each call sends its commands and suspends until Redis replies. Lettuce completes replies on its
 * event-loop thread, so each call hands its caller back on [dispatcher], never on that thread, where a caller with no
 * dispatcher of its own would otherwise hold up every reply on the connection.
 *
 * ## Errors
 *
 * As the [JournalStore] contract says, plus: a [recordCall] is rejected with [IllegalStateException] when the journal
 * already holds a call with its delivery index or call index. Redis's and Lettuce's failures (a lost connection, a
 * command timeout, an out-of-memory refusal) propagate as Lettuce's `RedisException`s, and an unconfirmed durability
 * wait as [RedisDurabilityException].
 *
 * A failed call may still have written: a reply can be lost after the script ran. Lettuce also re-sends commands that
 * were in flight when its connection dropped, once it has reconnected (unless `ClientOptions.autoReconnect` is off),
 * so an append whose first send ran fails its re-send as a duplicate seq. Either way the journal holds the record
 * once, and the library replays it, as the contract allows. Cancelling a call stops it waiting, not Redis running it.
 *
 * @param connection a connection with [ByteArrayCodec][io.lettuce.core.codec.ByteArrayCodec]: to a standalone server,
 *   or to the primary through Sentinel (`MasterReplica.connect`). The store doesn't close it.
 * @param keyPrefix the prefix of every key, without braces.
 * @param durability what a write waits for before returning.
 * @param dispatcher where callers resume once Redis has replied.
 */
public class RedisJournalStore(
    connection: StatefulRedisConnection<ByteArray, ByteArray>,
    keyPrefix: String = DEFAULT_KEY_PREFIX,
    private val durability: RedisDurability = RedisDurability.Applied,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : JournalStore {
    private val commands = connection.async()
    private val keys = RedisKeys(keyPrefix)

    override suspend fun claim(
        header: JournalHeader,
        epoch: Long?,
    ): Journal = offEventLoop(dispatcher) { claimRun(header, epoch) }

    override suspend fun recordCall(
        runId: String,
        epoch: Long,
        call: RecordedCall,
    ): Unit = offEventLoop(dispatcher) { recordCallRun(runId, epoch, call) }

    override suspend fun complete(
        runId: String,
        epoch: Long,
        programResultJson: String,
    ): Unit = offEventLoop(dispatcher) { completeRun(runId, epoch, programResultJson) }

    override suspend fun read(runId: String): Journal? = offEventLoop(dispatcher) { readJournal(runId) }

    override suspend fun listRunIds(prefix: String): List<String> =
        offEventLoop(dispatcher) { commands.listRunIds(keys, prefix) }

    override suspend fun delete(runId: String): Boolean =
        offEventLoop(dispatcher) {
            when (val status = deleteRun(runId, startedBeforeEpochMs = null)) {
                OK -> true
                MISSING -> false
                RUNNING -> error("Program run $runId has not finished; abandon it before deleting it")
                else -> error("Unexpected reply '$status' from the delete script")
            }
        }

    override suspend fun deleteFinishedBefore(
        prefix: String,
        startedBefore: Instant,
    ): List<String> =
        offEventLoop(dispatcher) {
            val cutoff = startedBefore.toEpochMilliseconds()
            commands.listRunIds(keys, prefix).filter { runId -> deleteRun(runId, cutoff) == OK }
        }

    /**
     * Runs the delete script on [runId], deleting it if it has finished and, unless [startedBeforeEpochMs] is `null`,
     * started before then; waits for the deletion to be durable. Returns the script's status.
     */
    private suspend fun deleteRun(
        runId: String,
        startedBeforeEpochMs: Long?,
    ): String {
        val reply =
            RedisScript.DELETE.run<List<Any?>>(
                commands,
                ScriptOutputType.MULTI,
                arrayOf(keys.run(runId), keys.records(runId), keys.index(runId)),
                startedBeforeEpochMs?.toString().orEmpty().bytes(),
            )
        val status = reply.text(0)
        if (status == OK) commands.awaitDurable(durability)
        return status
    }

    private suspend fun claimRun(
        header: JournalHeader,
        epoch: Long?,
    ): Journal {
        val reply =
            RedisScript.CLAIM.run<List<Any?>>(
                commands,
                ScriptOutputType.MULTI,
                arrayOf(keys.run(header.runId), keys.records(header.runId)),
                header.programHash.bytes(),
                header.randomSeed.toString().bytes(),
                header.startedAt
                    .toEpochMilliseconds()
                    .toString()
                    .bytes(),
                epoch?.toString().orEmpty().bytes(),
                header.codeModeToolName.orEmpty().bytes(),
            )
        return when (val status = reply.text(0)) {
            OK -> {
                commands.awaitDurable(durability)
                reply.toJournal(header.runId)
            }

            FENCED -> {
                throw FencedOutException(header.runId, epoch ?: 0, "the run is already at epoch ${reply.text(1)}")
            }

            else -> {
                error("Unexpected reply '$status' from the claim script")
            }
        }
    }

    private suspend fun recordCallRun(
        runId: String,
        epoch: Long,
        record: RecordedCall,
    ) {
        val reply =
            RedisScript.RECORD_CALL.run<List<Any?>>(
                commands,
                ScriptOutputType.MULTI,
                arrayOf(keys.run(runId), keys.records(runId), keys.index(runId)),
                epoch.toString().bytes(),
                record.deliveryIndex.toString().bytes(),
                record.callIndex.toString().bytes(),
                RecordCodec.encode(record),
            )
        when (val status = reply.text(0)) {
            OK -> commands.awaitDurable(durability)
            DUPLICATE_SEQ -> error("Program run $runId already has a record with seq ${record.deliveryIndex}")
            DUPLICATE_CALL -> error("Program run $runId already has a record of call ${record.callIndex}")
            else -> notWritable(runId, epoch, status, reply)
        }
    }

    private suspend fun completeRun(
        runId: String,
        epoch: Long,
        output: String,
    ) {
        val reply =
            RedisScript.COMPLETE.run<List<Any?>>(
                commands,
                ScriptOutputType.MULTI,
                arrayOf(keys.run(runId)),
                epoch.toString().bytes(),
                output.bytes(),
            )
        when (val status = reply.text(0)) {
            OK -> commands.awaitDurable(durability)
            else -> notWritable(runId, epoch, status, reply)
        }
    }

    private suspend fun readJournal(runId: String): Journal? {
        val reply =
            RedisScript.READ.run<List<Any?>>(
                commands,
                ScriptOutputType.MULTI,
                arrayOf(keys.run(runId), keys.records(runId)),
            )
        return when (val status = reply.text(0)) {
            OK -> reply.toJournal(runId)
            MISSING -> null
            else -> error("Unexpected reply '$status' from the read script")
        }
    }

    /** Why a record-call or complete script at [epoch] wrote nothing, from its [status] and [reply]; always throws. */
    private fun notWritable(
        runId: String,
        epoch: Long,
        status: String,
        reply: List<Any?>,
    ): Nothing =
        when (status) {
            MISSING -> error("Program run $runId was never claimed")
            FINISHED -> throw FencedOutException(runId, epoch, "the run has finished")
            FENCED -> throw FencedOutException(runId, epoch, "the run is at epoch ${reply.text(1)}")
            else -> error("Unexpected reply '$status' from a journal script")
        }

    /** The journal in an `ok` reply of the claim or read script. */
    private fun List<Any?>.toJournal(runId: String): Journal {
        val header =
            JournalHeader(
                runId,
                text(PROGRAM_HASH),
                text(SEED).toLong(),
                Instant.fromEpochMilliseconds(text(START_EPOCH_MS).toLong()),
                text(CODE_MODE_TOOL).ifEmpty { null },
            )
        val records =
            drop(FIRST_RECORD).map { element ->
                RecordCodec
                    .decode(checkNotNull(element as? ByteArray) { "Expected a record, got ${describe(element)}" })
            }
        val output = if (text(FINISHED_FLAG) == "1") text(OUTPUT) else null
        return Journal(header, text(EPOCH).toLong(), records, output)
    }

    public companion object {
        /** The key prefix both stores use unless told otherwise. */
        public const val DEFAULT_KEY_PREFIX: String = "codemode:"

        private const val OK = "ok"
        private const val MISSING = "missing"
        private const val FENCED = "fenced"
        private const val FINISHED = "finished"
        private const val RUNNING = "running"
        private const val DUPLICATE_SEQ = "duplicate-seq"
        private const val DUPLICATE_CALL = "duplicate-call"

        // Where each part of the journal is in an `ok` reply of the claim or read script, after the status.
        private const val PROGRAM_HASH = 1
        private const val SEED = 2
        private const val START_EPOCH_MS = 3
        private const val EPOCH = 4
        private const val FINISHED_FLAG = 5
        private const val OUTPUT = 6
        private const val CODE_MODE_TOOL = 7
        private const val FIRST_RECORD = 8
    }
}

/** How many keys `SCAN` looks at per call. */
private const val SCAN_COUNT = 1_000L

/** The ids of [keys]' runs that start with [prefix], from a `SCAN` of the keyspace for their run hashes. */
private suspend fun RedisAsyncCommands<ByteArray, ByteArray>.listRunIds(
    keys: RedisKeys,
    prefix: String,
): List<String> {
    val matching = ScanArgs.Builder.matches(keys.runsStartingWith(prefix)).limit(SCAN_COUNT)
    val found = mutableSetOf<String>()
    var cursor = scan(matching).await()
    cursor.keys.mapNotNullTo(found, keys::runIdOf)
    while (!cursor.isFinished) {
        cursor = scan(cursor, matching).await()
        cursor.keys.mapNotNullTo(found, keys::runIdOf)
    }
    return found.toList()
}
