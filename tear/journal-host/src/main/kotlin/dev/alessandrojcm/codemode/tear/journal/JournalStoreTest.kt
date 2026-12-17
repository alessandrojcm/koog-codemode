package dev.alessandrojcm.codemode.tear.journal

import dev.tear.host.Choice
import dev.tear.host.HostCtx
import dev.tear.host.Sent
import dev.tear.host.TearHostApp
import dev.tear.host.TearTest
import dev.tear.host.TestFailure
import dev.tear.host.World
import dev.tear.host.assertCond
import dev.tear.host.json.JsonValue
import dev.tear.host.json.asArray
import dev.tear.host.json.asLong
import dev.tear.host.json.asObject
import dev.tear.host.json.asString
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.TestInfo

/** One journal record as the test sees it: its place, and the node and epoch that wrote it. */
data class Written(
    val seq: Long,
    val node: String,
    val epoch: Long,
)

/** What the test saw succeed, each with the step it happened in. A round's facts share a step. */
class Facts {
    data class Acquired(
        val step: Int,
        val node: String,
        val run: String,
        val epoch: Long,
        val records: List<Written>,
    )

    data class Appended(
        val step: Int,
        val node: String,
        val run: String,
        val written: Written,
    )

    val acquired = mutableListOf<Acquired>()
    val appended = mutableListOf<Appended>()
}

/**
 * The [dev.alessandrojcm.codemode.durable.JournalStore] contract as a tear model test: nodes acquire a run's journal,
 * append to it and read it, in rounds whose actions run at once, against the store [factory] makes. Each reply is
 * judged against what earlier steps established; within a round the order is unknown, so a reply is only judged
 * against earlier steps, and the round as a whole is judged in [check].
 */
class JournalStoreTest(
    private val factory: JournalStoreFactory,
    private val parallel: Boolean,
) : TearTest<Facts> {
    override fun info(): TestInfo =
        TestInfo(
            id = "journal-${factory.name}-${if (parallel) "parallel" else "serial"}",
            description = "the JournalStore contract, with nodes racing for one run's journal",
            maxSteps = 12,
            hosts = listOf(HOST),
            concurrency = 2,
        )

    override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
        mapOf(HOST to { _ -> JournalNodes(factory.open(NODES), RUNS, parallel) })

    override fun state(): Facts = Facts()

    override fun choices(w: World<Facts>): List<Choice> =
        NODES.flatMap { node ->
            RUNS.flatMap { run ->
                listOf(
                    Choice.exact(action("acquire", node, run)),
                    Choice.exact(action("append", node, run), weight = 3),
                    Choice.exact(action("read", node, run)),
                )
            }
        }

    override fun act(
        w: World<Facts>,
        action: JsonValue,
    ) {
        val _ = w.send(HOST, action)
    }

    override fun reply(
        w: World<Facts>,
        sent: Sent,
        reply: JsonValue,
    ) {
        val action = checkNotNull(sent.action.asObject)
        val op = checkNotNull(action["op"]?.asString)
        val node = checkNotNull(action["node"]?.asString)
        val run = checkNotNull(action["run"]?.asString)
        val ok = reply.asObject?.get("ok") ?: return
        val earlier = { step: Int -> step < sent.step }
        when (op) {
            "acquire" -> {
                val journal = view(ok)
                w.state.acquired += Facts.Acquired(sent.step, node, run, journal.epoch, journal.records)
            }

            "append" -> {
                val epoch = checkNotNull(ok.asObject?.get("epoch")?.asLong)
                val seq = checkNotNull(ok.asObject?.get("seq")?.asLong)
                // An owner whose epoch an earlier step raised past can't write any more.
                val fencedBy = w.state.acquired.firstOrNull { it.run == run && earlier(it.step) && it.epoch > epoch }
                assertCond(
                    fencedBy == null,
                    "no-write-after-fence",
                    "$node appended seq $seq at epoch $epoch in step ${sent.step}, after ${fencedBy?.node} acquired " +
                        "epoch ${fencedBy?.epoch} in step ${fencedBy?.step}",
                )
                w.state.appended += Facts.Appended(sent.step, node, run, Written(seq, node, epoch))
            }
        }
    }

    override fun check(w: World<Facts>) {
        val snapshot = checkNotNull(w.snapshot(HOST)?.asObject)
        for (run in RUNS) {
            val stored =
                snapshot[run]
                    ?.asObject
                    ?.let(::view)
                    ?.records
                    .orEmpty()
            val acked =
                w.state.appended
                    .filter { it.run == run }
                    .map { it.written }
                    .sortedBy { it.seq }
            // Every append that succeeded is in the journal, and nothing else is.
            if (stored != acked) {
                throw TestFailure.mismatch(
                    "journal-is-the-acked-appends",
                    expected = jsonStr(acked.toString()),
                    observed = jsonStr(stored.toString()),
                    message = "$run holds $stored, but the appends that succeeded were $acked",
                )
            }
        }
    }

    /** A journal as [JournalNodes] encodes it. */
    private class View(
        val epoch: Long,
        val records: List<Written>,
    )

    private fun view(journal: JsonValue): View {
        val fields = checkNotNull(journal.asObject)
        return View(
            epoch = checkNotNull(fields["epoch"]?.asLong),
            records =
                checkNotNull(fields["records"]?.asArray).items.map { record ->
                    val r = checkNotNull(record.asObject)
                    Written(
                        checkNotNull(r["seq"]?.asLong),
                        checkNotNull(r["node"]?.asString),
                        checkNotNull(r["epoch"]?.asLong),
                    )
                },
        )
    }

    private companion object {
        const val HOST = "store"
        val NODES = listOf("n1", "n2")
        val RUNS = listOf("r1")

        fun action(
            op: String,
            node: String,
            run: String,
        ): JsonValue = jsonObj("op" to jsonStr(op), "node" to jsonStr(node), "run" to jsonStr(run))
    }
}
