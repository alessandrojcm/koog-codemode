package dev.alessandrojcm.codemode.tear.journal

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import dev.tear.host.TearHostApp
import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonValue
import dev.tear.host.json.asLong
import dev.tear.host.json.asObject
import dev.tear.host.json.asString
import dev.tear.host.json.jsonArr
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.schedule.StepScheduler
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.time.Instant

/**
 * The system under test: [JournalStore]s shared by several nodes, each acting as a program run's owner does. A node
 * remembers the epoch it last claimed a run with and the `seq` it appends next, and appends records naming itself and
 * that epoch, so the journal shows who wrote each record and when.
 *
 * Actions are `{"op": "claim" | "recordCall" | "complete" | "read", "node": …, "run": …, "epoch"?: n}`; `epoch` is a
 * claim's explicit epoch, absent for the next one. A reply is `{"ok": …}`, or `{"fenced" | "illegal" | "error" |
 * "skip": {"message", "epoch"}}` for a [FencedOutException], an [IllegalStateException], any other exception, or a
 * `recordCall` or `complete` by a node that never claimed the run; `epoch` is the one the call carried, `null` for
 * none.
 *
 * How a round's actions run is the [mode]'s: see [Mode].
 */
class JournalNodes(
    factory: JournalStoreFactory,
    nodes: List<String>,
    private val runs: List<String>,
    private val mode: Mode,
) : TearHostApp {
    enum class Mode {
        /**
         * One after another, in the order tear drew them: replays exactly, and is all a store whose calls are atomic
         * (one lock) can show.
         */
        SERIAL,

        /**
         * On threads of their own, released together, so their calls overlap inside the store (its transactions and
         * locks). The order is the JVM's, so a failure found this way may not replay.
         */
        PARALLEL,

        /**
         * On threads of their own, stepping through the store's choice points (see [Interleaving]) in the order tear's
         * scheduler picks: `--schedule random|pct` explores interleavings, and a failure replays from its token.
         */
        GATED,
    }

    private val gate = if (mode == Mode.GATED) StatementGate(StepScheduler()) else null
    private val stores = factory.open(nodes, gate ?: Interleaving.None)

    private class Owner {
        var epoch: Long? = null
        var nextSeq: Long = 0
    }

    private val owners = stores.nodes.keys.associateWith { runs.associateWith { Owner() } }
    private val threads =
        Executors.newCachedThreadPool { task -> Thread(task, "journal-node").apply { isDaemon = true } }

    override fun act(action: JsonValue): JsonValue = round(listOf(action)).single()

    override fun scheduler(): StepScheduler? = gate?.scheduler

    override fun round(actions: List<JsonValue>): List<JsonValue> =
        when (mode) {
            Mode.SERIAL -> actions.map(::perform)
            Mode.PARALLEL -> parallel(actions)
            Mode.GATED -> gated(actions)
        }

    /**
     * One task per node and run, which performs that owner's actions in turn: an owner takes turns with itself, and a
     * task that waited on another's lock in the JVM would look busy to the gate forever.
     */
    private fun gated(actions: List<JsonValue>): List<JsonValue> {
        val owners =
            actions.indices.groupBy { i -> actions[i].asObject?.let { it["node"]?.asString to it["run"]?.asString } }
        val tasks =
            owners.values.map { indices ->
                val first = checkNotNull(actions[indices.first()].asObject)
                "${first["node"]?.asString}/${first["run"]?.asString}" to { indices.map { it to perform(actions[it]) } }
            }
        val replies = checkNotNull(gate).run(tasks, threads).flatten().toMap()
        return actions.indices.map(replies::getValue)
    }

    private fun parallel(actions: List<JsonValue>): List<JsonValue> {
        val start = CountDownLatch(1)
        val replies =
            actions.map { action ->
                threads.submit<JsonValue> {
                    start.await()
                    perform(action)
                }
            }
        start.countDown()
        return replies.map { it.get(ROUND_TIMEOUT_S, TimeUnit.SECONDS) }
    }

    /**
     * Every run's journal as the observer reads it, `{run: journal or null}`, and under [LISTED] the run ids the
     * observer's [JournalStore.listRunIds] lists for the prefix `"r"`.
     */
    override fun observe(): JsonValue =
        runBlocking {
            val journals = runs.map { run -> run to (stores.observer.read(run)?.toJson() ?: JsonNull) }
            val listed =
                LISTED to
                    jsonArr(
                        stores.observer
                            .listRunIds("r")
                            .sorted()
                            .map(::jsonStr),
                    )
            jsonObj(*(journals + listed).toTypedArray())
        }

    override fun close() {
        threads.shutdownNow()
        stores.close()
    }

    private fun perform(action: JsonValue): JsonValue {
        val fields = checkNotNull(action.asObject) { "an action is an object: $action" }
        val op = checkNotNull(fields["op"]?.asString)
        val node = checkNotNull(fields["node"]?.asString)
        val run = checkNotNull(fields["run"]?.asString)
        val store = stores.nodes.getValue(node)
        val owner = owners.getValue(node).getValue(run)
        return synchronized(owner) {
            reply(if (op == "claim") fields["epoch"]?.asLong else owner.epoch) {
                runBlocking {
                    when (op) {
                        "claim" -> claim(store, owner, node, run, fields["epoch"]?.asLong)
                        "recordCall" -> recordCall(store, owner, node, run)
                        "complete" -> complete(store, owner, node, run)
                        "read" -> store.read(run)?.toJson() ?: JsonNull
                        else -> error("unknown op $op")
                    }
                }
            }
        }
    }

    private suspend fun claim(
        store: JournalStore,
        owner: Owner,
        node: String,
        run: String,
        epoch: Long?,
    ): JsonValue {
        // Each node brings a header of its own: the store must keep the first one.
        val journal =
            store
                .claim(
                    JournalHeader(
                        run,
                        programHash = "program of $node",
                        randomSeed = 1,
                        startedAt = Instant.fromEpochMilliseconds(0),
                    ),
                    epoch,
                )
        owner.epoch = journal.epoch
        owner.nextSeq = journal.calls.size.toLong()
        return journal.toJson()
    }

    private suspend fun recordCall(
        store: JournalStore,
        owner: Owner,
        node: String,
        run: String,
    ): JsonValue {
        val epoch = owner.epoch ?: return skip
        val seq = owner.nextSeq
        val record =
            RecordedCall(
                callIndex = seq,
                deliveryIndex = seq,
                tool = node,
                argumentsJson = """{"epoch":$epoch}""",
                result = RecordedResult.Returned("\"$node@$epoch#$seq\""),
            )
        store.recordCall(run, epoch, record)
        owner.nextSeq = seq + 1
        return jsonObj("seq" to jsonLong(seq), "epoch" to jsonLong(epoch))
    }

    private suspend fun complete(
        store: JournalStore,
        owner: Owner,
        node: String,
        run: String,
    ): JsonValue {
        val epoch = owner.epoch ?: return skip
        val output = "$node@$epoch"
        store.complete(run, epoch, output)
        return jsonObj("output" to jsonStr(output), "epoch" to jsonLong(epoch))
    }

    companion object {
        /** The key under which [observe] puts the run ids the store lists. */
        const val LISTED = "listed"

        private const val ROUND_TIMEOUT_S = 30L

        /** Not an outcome of the store: marks a `recordCall` or `complete` by a node that never claimed the run. */
        private val skip: JsonValue = jsonObj()

        /** [block]'s result as `{"ok": result}`, or what went wrong, with the [epoch] the call carried. */
        private fun reply(
            epoch: Long?,
            block: () -> JsonValue,
        ): JsonValue {
            fun failed(
                kind: String,
                message: String,
            ) = jsonObj(kind to jsonObj("message" to jsonStr(message), "epoch" to (epoch?.let(::jsonLong) ?: JsonNull)))
            return try {
                val result = block()
                if (result === skip) failed("skip", "never claimed") else jsonObj("ok" to result)
            } catch (e: FencedOutException) {
                failed("fenced", e.message.orEmpty())
            } catch (e: IllegalStateException) {
                failed("illegal", e.message.orEmpty())
            } catch (e: Exception) {
                // Anything else a store throws is reported, not raised: the test fails it by name.
                failed("error", "${e.javaClass.name}: ${e.message}")
            }
        }

        /** `{epoch, header, records: [{seq, node, epoch}], output}`: who wrote each record, at which epoch. */
        private fun Journal.toJson(): JsonValue =
            jsonObj(
                "epoch" to jsonLong(epoch),
                "header" to jsonStr(header.programHash),
                "records" to
                    jsonArr(
                        calls.map { record ->
                            val writtenAt = Regex("\"epoch\":(\\d+)").find(record.argumentsJson)?.groupValues?.get(1)
                            jsonObj(
                                "seq" to jsonLong(record.deliveryIndex),
                                "node" to jsonStr(record.tool),
                                "epoch" to jsonLong(checkNotNull(writtenAt).toLong()),
                            )
                        },
                    ),
                "output" to (programResultJson?.let(::jsonStr) ?: JsonNull),
            )
    }
}
