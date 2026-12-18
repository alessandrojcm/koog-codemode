package dev.alessandrojcm.codemode.tear.journal

import dev.tear.host.Choice
import dev.tear.host.HostCtx
import dev.tear.host.Sent
import dev.tear.host.TearHostApp
import dev.tear.host.TearTest
import dev.tear.host.TestFailure
import dev.tear.host.World
import dev.tear.host.assertCond
import dev.tear.host.json.JsonNull
import dev.tear.host.json.JsonValue
import dev.tear.host.json.asArray
import dev.tear.host.json.asLong
import dev.tear.host.json.asObject
import dev.tear.host.json.asString
import dev.tear.host.json.jsonLong
import dev.tear.host.json.jsonObj
import dev.tear.host.json.jsonStr
import dev.tear.host.wire.TestInfo

/** One journal record as the test sees it: its place, and the node and epoch that wrote it. */
data class Written(
    val seq: Long,
    val node: String,
    val epoch: Long,
)

/** A journal as [JournalNodes] encodes it. */
class View(
    val epoch: Long,
    val header: String,
    val records: List<Written>,
    val output: String?,
) {
    companion object {
        fun of(journal: JsonValue): View? {
            val fields = journal.asObject ?: return null
            return View(
                epoch = checkNotNull(fields["epoch"]?.asLong),
                header = checkNotNull(fields["header"]?.asString),
                records =
                    checkNotNull(fields["records"]?.asArray).items.map { record ->
                        val r = checkNotNull(record.asObject)
                        Written(
                            checkNotNull(r["seq"]?.asLong),
                            checkNotNull(r["node"]?.asString),
                            checkNotNull(r["epoch"]?.asLong),
                        )
                    },
                output = fields["output"]?.asString,
            )
        }
    }
}

/** What the test saw succeed, each with the step it happened in. A round's facts share a step. */
class Facts {
    data class Acquired(
        val step: Int,
        val node: String,
        val run: String,
        val journal: View,
    )

    data class Appended(
        val step: Int,
        val run: String,
        val written: Written,
    )

    data class Finished(
        val step: Int,
        val node: String,
        val run: String,
        val epoch: Long,
        val output: String,
    )

    /** A call the store refused: an explicit-epoch acquire at [epoch], or a write carrying [epoch]. */
    data class Refused(
        val step: Int,
        val op: String,
        val run: String,
        val epoch: Long?,
        val what: String,
    )

    val acquired = mutableListOf<Acquired>()
    val appended = mutableListOf<Appended>()
    val finished = mutableListOf<Finished>()
    val refused = mutableListOf<Refused>()

    /** The header each run was first seen with. */
    val headers = mutableMapOf<String, String>()

    /** What each reply was (`acquire:fenced`, …), by step, for coverage. */
    val outcomes = mutableListOf<Pair<Int, String>>()

    fun acquiredEpochs(
        run: String,
        upTo: (Int) -> Boolean,
    ): List<Long> = acquired.filter { it.run == run && upTo(it.step) }.map { it.journal.epoch }

    fun finishedBy(
        run: String,
        upTo: (Int) -> Boolean,
    ): Finished? = finished.firstOrNull { it.run == run && upTo(it.step) }
}

/**
 * The [dev.alessandrojcm.codemode.durable.JournalStore] contract as a tear model test: three nodes acquire two runs'
 * journals (each bringing a header of its own, some with an explicit epoch), append to them, finish them and read them,
 * in rounds whose actions run together, against the stores [factory] makes.
 *
 * The order of a round's actions is unknown to the test, so a reply is judged only against what earlier steps
 * established, plus what no order could explain; [check] judges the round as a whole against the journals at quiet.
 */
class JournalStoreTest(
    private val factory: JournalStoreFactory,
    private val mode: JournalNodes.Mode,
) : TearTest<Facts> {
    override fun info(): TestInfo =
        TestInfo(
            id = "journal-${factory.name}-${mode.name.lowercase()}",
            description = "the JournalStore contract, with nodes racing for two runs' journals",
            maxSteps = 20,
            hosts = listOf(HOST),
            concurrency = 3,
        )

    override fun hosts(): Map<String, (HostCtx) -> TearHostApp> =
        mapOf(HOST to { _ -> JournalNodes(factory, NODES, RUNS, mode) })

    override fun state(): Facts = Facts()

    override fun choices(w: World<Facts>): List<Choice> {
        val journals = w.snapshot(HOST)?.asObject
        return RUNS.flatMap { run ->
            // Most actions go to r1, so its owners collide; r2 checks that runs stay apart.
            val weight = if (run == RUNS.first()) 3 else 1
            val current = journals?.get(run)?.let(View::of)?.epoch ?: 0
            NODES.flatMap { node ->
                val acquires =
                    listOf(
                        Choice.exact(action("acquire", node, run), weight * 2),
                        // An explicit epoch: the current one (stale), the next, or one further ahead.
                        Choice.exact(action("acquire", node, run, epoch = current), weight),
                        Choice.exact(action("acquire", node, run, epoch = current + 1), weight),
                        Choice.exact(action("acquire", node, run, epoch = current + 2), weight),
                        Choice.exact(action("read", node, run), weight),
                    )
                // Writes only from a node that has acquired the run once: the owner, or a stale one.
                val owned = w.state.acquired.any { it.node == node && it.run == run }
                val writes =
                    listOf(
                        Choice.exact(action("append", node, run), weight * 6),
                        Choice.exact(action("finish", node, run), weight),
                    )
                if (owned) acquires + writes else acquires
            }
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
        val explicit = action["epoch"]?.asLong
        val outcome = checkNotNull(reply.asObject?.keys?.single())
        val result = checkNotNull(reply.asObject?.get(outcome))
        w.state.outcomes += sent.step to "$op${if (explicit != null) "(epoch)" else ""}:$outcome"
        val step = sent.step
        val earlier = { s: Int -> s < step }
        val what = "$node's $op of $run${explicit?.let { " at epoch $it" }.orEmpty()} in step $step"
        val message = result.asObject?.get("message")?.asString
        assertCond(outcome != "error", "store-error", "$what threw: $message")
        when (op) {
            "acquire" -> {
                when (outcome) {
                    "ok" -> {
                        acquired(w, step, node, run, explicit, checkNotNull(View.of(result)), what)
                    }

                    "fenced" -> {
                        w.state.refused += Facts.Refused(step, op, run, explicit, "$what was fenced: $message")
                    }

                    else -> {
                        failTest("acquire-unexpected", "$what: $reply")
                    }
                }
            }

            "append", "finish" -> {
                when (outcome) {
                    "ok" -> {
                        val epoch = checkNotNull(result.asObject?.get("epoch")?.asLong)
                        val fencedBy =
                            w.state
                                .acquiredEpochs(run, earlier)
                                .filter { it > epoch }
                                .maxOrNull()
                        assertCond(
                            fencedBy == null,
                            "no-write-after-fence",
                            "$what succeeded at epoch $epoch, after an earlier step acquired epoch $fencedBy",
                        )
                        val done = w.state.finishedBy(run, earlier)
                        assertCond(
                            done == null,
                            "no-write-after-finish",
                            "$what succeeded at epoch $epoch, after ${done?.node} finished it in step ${done?.step}",
                        )
                        if (op == "append") {
                            val seq = checkNotNull(result.asObject?.get("seq")?.asLong)
                            w.state.appended += Facts.Appended(step, run, Written(seq, node, epoch))
                        } else {
                            val other = w.state.finished.firstOrNull { it.run == run }
                            assertCond(other == null, "finish-once", "$what succeeded after ${other?.node}'s")
                            val output = checkNotNull(result.asObject?.get("output")?.asString)
                            w.state.finished += Facts.Finished(step, node, run, epoch, output)
                        }
                    }

                    "fenced", "illegal" -> {
                        val epoch = checkNotNull(result.asObject?.get("epoch")?.asLong)
                        w.state.refused +=
                            Facts.Refused(step, op, run, epoch, "$what at epoch $epoch: $outcome, $message")
                    }

                    // A node that never acquired the run tried to write: nothing reached the store.
                    "skip" -> {}

                    else -> {
                        failTest("write-unexpected", "$what: $reply")
                    }
                }
            }

            "read" -> {
                val journal = View.of(result) ?: return
                sawHeader(w, run, journal.header, what)
                val durable =
                    w.state.appended
                        .filter { it.run == run && earlier(it.step) }
                        .map { it.written }
                val missing = durable - journal.records.toSet()
                assertCond(missing.isEmpty(), "read-sees-durable-appends", "$what misses earlier appends $missing")
                val after =
                    w
                        .snapshot(HOST)
                        ?.asObject
                        ?.get(run)
                        ?.let(View::of)
                assertCond(
                    after != null && after.records.take(journal.records.size) == journal.records,
                    "read-is-a-prefix",
                    "$what returned ${journal.records}, not a prefix of the journal after the round, ${after?.records}",
                )
            }
        }
    }

    private fun acquired(
        w: World<Facts>,
        step: Int,
        node: String,
        run: String,
        explicit: Long?,
        journal: View,
        what: String,
    ) {
        val epoch = journal.epoch
        val before = w.state.acquiredEpochs(run) { it < step }.maxOrNull() ?: 0
        assertCond(epoch > before, "epoch-rises", "$what got epoch $epoch, not above $before from earlier steps")
        val twin = w.state.acquired.firstOrNull { it.run == run && it.journal.epoch == epoch }
        assertCond(twin == null, "one-owner-per-epoch", "$what got epoch $epoch, which ${twin?.node} also holds")
        if (explicit != null) {
            assertCond(epoch == explicit, "explicit-epoch-is-taken", "$what got epoch $epoch")
        }
        sawHeader(w, run, journal.header, what)
        val durable =
            w.state.appended
                .filter { it.run == run && it.step < step }
                .map { it.written }
        val missing = durable - journal.records.toSet()
        assertCond(missing.isEmpty(), "acquire-sees-durable-appends", "$what misses earlier appends $missing")
        w.state.acquired += Facts.Acquired(step, node, run, journal)
    }

    private fun sawHeader(
        w: World<Facts>,
        run: String,
        header: String,
        what: String,
    ) {
        val first = w.state.headers.getOrPut(run) { header }
        assertCond(header == first, "header-never-changes", "$what shows header '$header', first seen as '$first'")
    }

    override fun check(w: World<Facts>) {
        val journals = checkNotNull(w.snapshot(HOST)?.asObject)
        for (run in RUNS) {
            val journal = journals[run]?.let(View::of)
            val acked =
                w.state.appended
                    .filter { it.run == run }
                    .map { it.written }
                    .sortedBy { it.seq }
            val stored = journal?.records.orEmpty()
            // Every append that succeeded is in the journal, in seq order, and nothing else is.
            if (stored != acked) {
                throw TestFailure.mismatch(
                    "journal-is-the-acked-appends",
                    expected = jsonStr(acked.toString()),
                    observed = jsonStr(stored.toString()),
                    message = "$run holds $stored, but the appends that succeeded were $acked",
                )
            }
            assertCond(
                stored.map { it.seq } == stored.indices.map { it.toLong() },
                "seqs-are-contiguous",
                "$run's seqs are ${stored.map { it.seq }}",
            )
            assertCond(
                stored.zipWithNext().all { (a, b) -> a.epoch <= b.epoch },
                "no-record-after-fence",
                "$run's records go back to an older epoch: $stored",
            )
            val owners =
                w.state.acquired
                    .filter { it.run == run }
                    .associate { it.journal.epoch to it.node }
            val strangers = stored.filter { owners[it.epoch] != it.node }
            assertCond(strangers.isEmpty(), "only-the-owner-writes", "$run has records from non-owners: $strangers")
            val latest = w.state.acquiredEpochs(run) { true }.maxOrNull()
            if (latest == null) {
                assertCond(journal == null, "no-journal-before-acquire", "$run exists, never acquired")
            } else {
                expectEqual("epoch-is-the-latest-acquire", jsonLong(latest), jsonLong(journal?.epoch ?: 0))
            }
            val finish = w.state.finished.firstOrNull { it.run == run }
            expectEqual(
                "output-is-the-finish",
                finish?.output?.let(::jsonStr) ?: JsonNull,
                journal?.output?.let(::jsonStr) ?: JsonNull,
            )
            checkRound(w, run)
            checkRefusals(w, run)
        }
        // runIds lists exactly the runs that have a journal; the observer reads at quiet, so nothing races it.
        val listed =
            journals[JournalNodes.LISTED]
                ?.asArray
                ?.items
                ?.map { checkNotNull(it.asString) }
        val existing = RUNS.filter { journals[it]?.let(View::of) != null }
        assertCond(
            listed == existing,
            "runIds-lists-the-journals",
            "runIds(\"r\") is $listed, the journals are $existing",
        )
        w.state.outcomes
            .filter { it.first == w.step }
            .forEach { w.collect(it.second) }
    }

    /**
     * A round's writes and acquires happened in some order: a write that succeeded at an epoch below one an acquire of
     * the same round took came first, so that acquire returned it.
     */
    private fun checkRound(
        w: World<Facts>,
        run: String,
    ) {
        val acquires = w.state.acquired.filter { it.run == run && it.step == w.step }
        for (acquire in acquires) {
            val before =
                w.state.appended.filter {
                    it.run == run && it.step == w.step && it.written.epoch < acquire.journal.epoch
                }
            val missing = before.map { it.written } - acquire.journal.records.toSet()
            assertCond(
                missing.isEmpty(),
                "acquire-returns-the-writes-it-fenced",
                "${acquire.node} acquired $run at epoch ${acquire.journal.epoch} in step ${w.step}, " +
                    "which also appended $missing at lower epochs, but its journal lacks them: ${acquire.journal.records}",
            )
            val finish =
                w.state.finished.firstOrNull { it.run == run && it.step == w.step && it.epoch < acquire.journal.epoch }
            if (finish != null) {
                expectEqual(
                    "acquire-returns-the-finish-it-fenced",
                    jsonStr(finish.output),
                    acquire.journal.output?.let(::jsonStr) ?: JsonNull,
                )
            }
        }
    }

    /**
     * Every refusal in this round had a cause by its end: an explicit epoch at or below one taken, a write below a newer
     * owner's epoch or after a finish. A next epoch is never refused.
     */
    private fun checkRefusals(
        w: World<Facts>,
        run: String,
    ) {
        val sofar = { s: Int -> s <= w.step }
        val highest = w.state.acquiredEpochs(run, sofar).maxOrNull() ?: 0
        val done = w.state.finishedBy(run, sofar) != null
        for (refusal in w.state.refused.filter { it.run == run && it.step == w.step }) {
            val epoch = refusal.epoch
            if (refusal.op == "acquire") {
                assertCond(
                    epoch != null && epoch <= highest,
                    "acquire-refused-without-cause",
                    "${refusal.what}, but the highest epoch taken by the end of the round is $highest",
                )
            } else {
                assertCond(
                    epoch != null && (epoch < highest || done),
                    "write-refused-without-cause",
                    "${refusal.what}, with no newer owner (highest epoch $highest) and no finish",
                )
            }
        }
    }

    private companion object {
        const val HOST = "store"
        val NODES = listOf("n1", "n2", "n3")
        val RUNS = listOf("r1", "r2")

        fun action(
            op: String,
            node: String,
            run: String,
            epoch: Long? = null,
        ): JsonValue {
            val fields =
                mutableListOf<Pair<String, JsonValue>>(
                    "op" to jsonStr(op),
                    "node" to jsonStr(node),
                    "run" to jsonStr(run),
                )
            if (epoch != null) fields += "epoch" to jsonLong(epoch)
            return jsonObj(*fields.toTypedArray())
        }

        fun failTest(
            name: String,
            message: String,
        ): Nothing = throw TestFailure.assertion(name, message)

        fun expectEqual(
            name: String,
            expected: JsonValue,
            observed: JsonValue,
        ) {
            if (expected != observed) throw TestFailure.mismatch(name, expected, observed)
        }
    }
}
