package dev.alessandrojcm.codemode.tear.journal

import dev.alessandrojcm.codemode.durable.CallResult
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalRecord
import dev.alessandrojcm.codemode.durable.JournalStore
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
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The system under test: [JournalStore]s shared by several nodes, each acting as a program run's owner does. A node
 * remembers the epoch it last acquired a run with and the `seq` it appends next, and appends records naming itself and
 * that epoch, so the journal shows who wrote each record and when.
 *
 * Actions are `{"op": "acquire" | "append" | "finish" | "read", "node": …, "run": …, "epoch"?: n}`; `epoch` is an
 * acquire's explicit epoch, absent for the next one. A reply is `{"ok": …}`, or `{"fenced" | "illegal" | "error" |
 * "skip": message}` for a [FencedOutException], an [IllegalStateException], any other exception, or an append or finish
 * by a node that never acquired the run.
 *
 * With [parallel], a round's actions run on threads of their own, released together, so their calls overlap inside the
 * store (its transactions and locks); one node's actions on one run still take turns, as one owner's appends do. That
 * order is the JVM's, so a failure found this way may not replay. Otherwise a round's actions run one after another in
 * the order tear drew them, which replays exactly and is all a store whose calls are atomic (one lock) can show.
 */
class JournalNodes(
    private val stores: TrialStores,
    private val runs: List<String>,
    private val parallel: Boolean,
) : TearHostApp {
    private class Owner {
        var epoch: Long? = null
        var nextSeq: Long = 0
    }

    private val owners = stores.nodes.keys.associateWith { runs.associateWith { Owner() } }
    private val threads =
        Executors.newCachedThreadPool { task -> Thread(task, "journal-node").apply { isDaemon = true } }

    override fun act(action: JsonValue): JsonValue = round(listOf(action)).single()

    override fun round(actions: List<JsonValue>): List<JsonValue> {
        if (!parallel) {
            return actions.map(::perform)
        }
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

    /** Every run's journal as the observer reads it: `{run: journal or null}`. */
    override fun observe(): JsonValue =
        jsonObj(runs.associateWith { run -> runBlocking { stores.observer.read(run) }?.toJson() ?: JsonNull })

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
            reply {
                runBlocking {
                    when (op) {
                        "acquire" -> acquire(store, owner, node, run, fields["epoch"]?.asLong)
                        "append" -> append(store, owner, node, run)
                        "finish" -> finish(store, owner, node, run)
                        "read" -> store.read(run)?.toJson() ?: JsonNull
                        else -> error("unknown op $op")
                    }
                }
            }
        }
    }

    private suspend fun acquire(
        store: JournalStore,
        owner: Owner,
        node: String,
        run: String,
        epoch: Long?,
    ): JsonValue {
        // Each node brings a header of its own: the store must keep the first one.
        val journal =
            store.acquire(JournalHeader(run, programHash = "program of $node", seed = 1, startEpochMs = 0), epoch)
        owner.epoch = journal.epoch
        owner.nextSeq = journal.records.size.toLong()
        return journal.toJson()
    }

    private suspend fun append(
        store: JournalStore,
        owner: Owner,
        node: String,
        run: String,
    ): JsonValue {
        val epoch = owner.epoch ?: return skip
        val seq = owner.nextSeq
        val record =
            JournalRecord(
                callId = seq,
                seq = seq,
                tool = node,
                argsJson = """{"epoch":$epoch}""",
                result = CallResult.Success("\"$node@$epoch#$seq\""),
            )
        store.append(run, epoch, record)
        owner.nextSeq = seq + 1
        return jsonObj("seq" to jsonLong(seq), "epoch" to jsonLong(epoch))
    }

    private suspend fun finish(
        store: JournalStore,
        owner: Owner,
        node: String,
        run: String,
    ): JsonValue {
        val epoch = owner.epoch ?: return skip
        val output = "$node@$epoch"
        store.finish(run, epoch, output)
        return jsonObj("output" to jsonStr(output), "epoch" to jsonLong(epoch))
    }

    private companion object {
        const val ROUND_TIMEOUT_S = 30L

        /** Not an outcome of the store: marks an append or finish by a node that never acquired the run. */
        val skip: JsonValue = jsonObj("skip" to jsonStr("never acquired"))

        fun reply(block: () -> JsonValue): JsonValue =
            try {
                val result = block()
                if (result === skip) result else jsonObj("ok" to result)
            } catch (e: FencedOutException) {
                jsonObj("fenced" to jsonStr(e.message.orEmpty()))
            } catch (e: IllegalStateException) {
                jsonObj("illegal" to jsonStr(e.message.orEmpty()))
            } catch (e: Exception) {
                // Anything else a store throws is reported, not raised: the test fails it by name.
                jsonObj("error" to jsonStr("${e.javaClass.name}: ${e.message}"))
            }

        /** `{epoch, header, records: [{seq, node, epoch}], output}`: who wrote each record, at which epoch. */
        fun Journal.toJson(): JsonValue =
            jsonObj(
                "epoch" to jsonLong(epoch),
                "header" to jsonStr(header.programHash),
                "records" to
                    jsonArr(
                        records.map { record ->
                            val writtenAt = Regex("\"epoch\":(\\d+)").find(record.argsJson)?.groupValues?.get(1)
                            jsonObj(
                                "seq" to jsonLong(record.seq),
                                "node" to jsonStr(record.tool),
                                "epoch" to jsonLong(checkNotNull(writtenAt).toLong()),
                            )
                        },
                    ),
                "output" to (output?.let(::jsonStr) ?: JsonNull),
            )
    }
}
