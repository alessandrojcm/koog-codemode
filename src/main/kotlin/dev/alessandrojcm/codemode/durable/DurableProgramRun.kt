package dev.alessandrojcm.codemode.durable

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import dev.alessandrojcm.codemode.ProgramResult
import dev.alessandrojcm.codemode.abortingOnCancel
import dev.alessandrojcm.codemode.completedCall
import dev.alessandrojcm.codemode.ffi.CodeModeRuntime
import dev.alessandrojcm.codemode.ffi.Determinism
import dev.alessandrojcm.codemode.ffi.Divergence
import dev.alessandrojcm.codemode.ffi.DurableOptions
import dev.alessandrojcm.codemode.ffi.ProgramOutcome
import dev.alessandrojcm.codemode.ffi.RunStart
import dev.alessandrojcm.codemode.ffi.SnapshotSink
import dev.alessandrojcm.codemode.ffi.ToolOutcome
import dev.alessandrojcm.codemode.ffi.ToolReply
import dev.alessandrojcm.codemode.programResultJson
import dev.alessandrojcm.codemode.toJson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock

/**
 * Makes the program run a [CodeModeTool][dev.alessandrojcm.codemode.CodeModeTool] executes in this coroutine context
 * durable: each tool result is appended to [runId]'s journal in [store] before the program receives it, and running
 * the same program under the same [runId] again replays the journal.
 *
 * On replay, a call whose call key is journaled gets its recorded result without the tool running, in the recorded
 * delivery order; the first call with no record, and every call after it, runs live and is appended. A run that
 * finished returns its recorded output without running at all, even when [epoch] is too low to acquire it: a finished
 * journal takes no more writes, so there is no owner to fence. Call keys are `<runId>:<generation>:<callId>`, with the
 * [generation][JournalHeader.generation] of the run's journal. `Math.random`, `crypto` and `Date.now` come from the
 * journal's header, so they give the same values on replay; `Date.now` never advances during a run.
 *
 * Each execution acquires the run with a new epoch, fencing out any earlier owner: [epoch] `null` takes the next one,
 * while a supervisor that numbers its attempts passes the attempt number (see [JournalStore.acquire]).
 *
 * The run fails, instead of handing the program an error, when the journal cannot be written ([FencedOutException]
 * or the store's own failure), when [runId]'s journal belongs to another program ([ProgramMismatchException]), or when
 * the replay diverges from the journal ([ReplayDivergedException]): a replayed call differs from its record, or the
 * replay stalls, waiting for a result whose call the program never makes. A call that was running when a run died runs
 * again on replay: tools see the call key in their metadata (see
 * [CodeModeTool.CALL_KEY][dev.alessandrojcm.codemode.CodeModeTool.CALL_KEY]) and must dedupe on it to apply an effect
 * only once.
 *
 * ## Snapshots
 *
 * With [snapshots], the run also saves a [snapshot][ProgramSnapshot] of its VM each time [snapshotEvery] more results
 * have been delivered, and a recovery resumes from the latest one instead of replaying the whole journal (ADR 0003).
 * Snapshots only save time; the journal stays the source of truth:
 * - The count is not exact. Once [snapshotEvery] more results have been delivered, the run is stopped at its next
 *   step boundary, and results delivered meanwhile are in the snapshot too. A stop psychoscript refuses skips that
 *   snapshot, and the run asks again [snapshotEvery] results later.
 * - A snapshot is saved only after every result it covers is journaled, and in the background: the run doesn't wait
 *   for [SnapshotStore.put]. Taking one stops the run at its next step boundary and resumes it in place, which costs
 *   about a fifth of a millisecond for a small program and grows with its state: about half a millisecond for 75 KB.
 * - A recovery uses the latest snapshot only if it was written by this library's psychoscript build, the journal holds
 *   every result it covers, and its bytes are intact and belong to this run and program. It then replays only the
 *   records after it. Otherwise it replays the whole journal, with the same result.
 * - The run's snapshots are deleted once it finishes.
 * - A failed [SnapshotStore.put], [SnapshotStore.latest] or [SnapshotStore.delete] is logged and the run carries on.
 *
 * @property store the journal.
 * @property runId the program run's identity, unique per `run_code` call.
 * @property epoch the epoch to acquire the run with; `null` takes the next one.
 * @property snapshots where the run's snapshots go; `null` takes none, and recovery always replays the whole journal.
 * @property snapshotEvery how many results are delivered before the run asks for the next snapshot; must be positive.
 */
public class DurableProgramRun(
    public val store: JournalStore,
    public val runId: String,
    public val epoch: Long? = null,
    public val snapshots: SnapshotStore? = null,
    public val snapshotEvery: Int = DEFAULT_SNAPSHOT_EVERY,
) : AbstractCoroutineContextElement(DurableProgramRun) {
    init {
        require(snapshotEvery > 0) { "snapshotEvery must be positive, was $snapshotEvery" }
    }

    /** The key of [DurableProgramRun] in a coroutine context. */
    public companion object Key : CoroutineContext.Key<DurableProgramRun> {
        /**
         * [snapshotEvery]'s default. A snapshot of a small program costs about as much as replaying a dozen results
         * from an in-memory journal, so this keeps snapshots under a tenth of a run's cost while a recovery replays at
         * most this many results.
         */
        public const val DEFAULT_SNAPSHOT_EVERY: Int = 32
    }
}

/** A durable program run this process owns, from its acquisition until it finishes. */
internal class JournaledRun private constructor(
    private val store: JournalStore,
    journal: Journal,
    private val snapshotting: Snapshotting? = null,
) {
    val runId: String = journal.header.runId

    /**
     * What every call key of this run starts with, `<runId>:<generation>`: the generation tells this journal's calls
     * from those of a journal the run id had before it was deleted.
     */
    private val keyPrefix: String = "$runId:${journal.header.generation}"

    /** The [generation][JournalHeader.generation] of the run's journal. */
    val generation: String = journal.header.generation

    /** The epoch this process acquired the run with. */
    val epoch: Long = journal.epoch
    val determinism = Determinism(journal.header.seed.toULong(), journal.header.startEpochMs)

    /** The journal's records by call id: the calls replay answers. */
    private val replayed: Map<Long, JournalRecord> = journal.records.associateBy { it.callId }

    /** The journal's records as acquired, by seq. */
    private val records: List<JournalRecord> = journal.records

    /** Serializes appends, so seqs are assigned in the order records reach the journal. */
    private val appending = Mutex()

    /** How many records the journal holds: read without [appending] when a snapshot is saved. */
    @Volatile
    private var nextSeq = journal.records.size.toLong()

    /** The records this process appended, in seq order, guarded by [appending]. */
    private val appended = mutableListOf<JournalRecord>()

    private val replayedCalls = AtomicInteger()
    private val startedCalls = AtomicInteger()
    private val liveCalls = AtomicInteger()

    /** How many calls the journal has answered so far, without running them. */
    val replayedCount: Int get() = replayedCalls.get()

    /** How many calls have run live and been appended so far. */
    val liveCount: Int get() = liveCalls.get()

    /** How many calls started to run live but have no record yet: still running, failed to append, or cut off. */
    val unjournaledCount: Int get() = startedCalls.get() - liveCalls.get()

    /** How many results the snapshot this run resumed from had delivered, once it has started from one. */
    @Volatile
    var resumedFromSnapshot: Long? = null
        private set

    /**
     * Every call made so far, by call id. Taking a snapshot drops the calls in flight and the resumed run makes them
     * again with the same call key; they get the first call's reply, so a tool runs at most once per call key here.
     */
    private val calls = ConcurrentHashMap<Long, MadeCall>()

    private class MadeCall(
        val tool: String,
        val argsJson: String,
        val reply: CompletableDeferred<ToolReply>,
    )

    init {
        journal.records.forEachIndexed { index, record ->
            check(record.seq == index.toLong()) {
                "Program run $runId's journal is corrupt: record $index has seq ${record.seq}"
            }
        }
        check(replayed.size == journal.records.size) {
            "Program run $runId's journal is corrupt: it records a call twice"
        }
    }

    /**
     * Answers the call [callKey] from the journal, or runs it with [live] and appends its result. Returns once the
     * result may be released to the program, with its seq. A call key made again gets the reply the first call gets.
     * Throws when the run must stop.
     */
    suspend fun call(
        callKey: String,
        tool: String,
        argsJson: String,
        live: suspend () -> CallResult,
    ): ToolReply {
        val callId = callIdOf(callKey)
        val made = MadeCall(tool, argsJson, CompletableDeferred())
        val first = calls.putIfAbsent(callId, made)
        if (first != null) {
            if (first.tool != tool || first.argsJson != argsJson) {
                throw ReplayDivergedException(
                    runId,
                    callId,
                    "the call was made as ${first.tool}(${first.argsJson}), then again as $tool($argsJson)",
                )
            }
            return first.reply.await()
        }
        try {
            return answer(callId, tool, argsJson, live).also { val _ = made.reply.complete(it) }
        } finally {
            // Unanswered: the run is ending, and a call made again ends with it.
            made.reply.cancel()
        }
    }

    private suspend fun answer(
        callId: Long,
        tool: String,
        argsJson: String,
        live: suspend () -> CallResult,
    ): ToolReply {
        val recorded = replayed[callId]
        if (recorded != null) {
            if (recorded.tool != tool || recorded.argsJson != argsJson) {
                throw ReplayDivergedException(
                    runId,
                    callId,
                    "the journal has ${recorded.tool}(${recorded.argsJson}), the program called $tool($argsJson)",
                )
            }
            val _ = replayedCalls.incrementAndGet()
            return reply(recorded.seq, recorded.result)
        }
        val _ = startedCalls.incrementAndGet()
        val result = live()
        val seq =
            appending.withLock {
                val seq = nextSeq
                val record = JournalRecord(callId, seq, tool, argsJson, result)
                store.append(runId, epoch, record)
                appended += record
                nextSeq = seq + 1
                seq
            }
        val _ = liveCalls.incrementAndGet()
        return reply(seq, result)
    }

    /**
     * Runs [code] in [runtime] as this run, with the globals [bindingsJson] binds: from the start, replaying the
     * journal, or from the snapshot chosen when it was acquired, taking snapshots as it goes. Aborts the native run if
     * the caller is cancelled.
     *
     * Throws [ReplayDivergedException] when the replay stalls or delivers a result twice.
     */
    suspend fun execute(
        runtime: CodeModeRuntime,
        code: String,
        bindingsJson: String?,
    ): ProgramOutcome {
        val journaled = records.size.toLong()
        val durable =
            if (snapshotting == null) {
                val options = DurableOptions(journaled.toULong(), snapshotEvery = null, resume = null)
                runtime.abortingOnCancel { executeDurable(code, keyPrefix, bindingsJson, options, NoSnapshots) }
            } else {
                val options = snapshotting.options(journaled)
                snapshotting
                    .writing({ nextSeq }) { sink ->
                        runtime.abortingOnCancel { executeDurable(code, keyPrefix, bindingsJson, options, sink) }
                    }.also { snapshotting.started(it.start) }
            }
        (durable.start as? RunStart.FromSnapshot)?.let { resumedFromSnapshot = it.delivered.toLong() }
        durable.divergence?.let { throw diverged(it) }
        return durable.outcome
    }

    private fun diverged(divergence: Divergence): ReplayDivergedException {
        val (seq, detail) =
            when (divergence) {
                is Divergence.Stalled -> {
                    divergence.waitingFor.toLong() to
                        "the replay stalled: the journal delivered this call's result as result " +
                        "${divergence.waitingFor}, but the program never made the call, so no later result can reach it"
                }

                is Divergence.Repeated -> {
                    divergence.seq.toLong() to
                        "result ${divergence.seq}, this call's, was answered again after the program had received it"
                }
            }
        val record =
            checkNotNull(records.getOrNull(seq.toInt())) {
                "Program run $runId waits for result $seq, which its journal does not hold"
            }
        return ReplayDivergedException(runId, record.callId, detail)
    }

    /**
     * The calls the journal holds now, in delivery order: those acquired with it and those this process appended. Call
     * it once the program has ended.
     */
    suspend fun completedCalls(): List<ProgramResult.Call> =
        appending.withLock { (records + appended).map { completedCall(it.tool, it.argsJson, it.result) } }

    /** Records the run's [result] as its output, in JSON, and deletes its snapshots. */
    suspend fun finish(result: ProgramResult) {
        store.finish(runId, epoch, result.toJson().toString())
        snapshotting?.deleteAll()
    }

    private fun callIdOf(callKey: String): Long {
        val prefix = "$keyPrefix:"
        check(callKey.startsWith(prefix)) { "Call key $callKey does not belong to program run $runId" }
        return callKey.removePrefix(prefix).toLong()
    }

    /** What acquiring a run found. */
    sealed interface Acquired {
        /**
         * The run had finished with [result]. Acquiring it raised its epoch to [epoch]; or, if the acquire was fenced
         * out, [epoch] is the run's current one.
         */
        data class Finished(
            val result: ProgramResult,
            val epoch: Long,
        ) : Acquired

        /** The run is this process's to execute, replaying its journal. */
        data class Running(
            val run: JournaledRun,
        ) : Acquired
    }

    companion object {
        /** Acquires [durable]'s run for [code] with [tools] and [inputs], run by code-mode tool [codeModeTool]. */
        suspend fun acquire(
            durable: DurableProgramRun,
            code: String,
            tools: Collection<ToolDescriptor>,
            inputs: JsonObject?,
            codeModeTool: String,
        ): Acquired {
            val hash = programHash(code, tools, inputs)
            // Checked before acquiring too, so a mismatched program does not fence out the run's rightful owner.
            durable.store.read(durable.runId)?.checkProgram(hash)
            val startEpochMs = Clock.System.now().toEpochMilliseconds()
            val header = JournalHeader(durable.runId, hash, Random.nextLong(), startEpochMs, codeModeTool)
            val journal =
                try {
                    durable.store.acquire(header, durable.epoch)
                } catch (fenced: FencedOutException) {
                    // A finished run takes no more writes, so its output is safe to return to an owner whose epoch is
                    // too low: an attempt numbered by a supervisor after an operator abandoned the run, for example.
                    durable.store.read(durable.runId)?.takeIf { it.output != null } ?: throw fenced
                }
            journal.checkProgram(hash)
            val output = journal.output
            return if (output != null) {
                Acquired.Finished(decodeOutput(durable.runId, output), journal.epoch)
            } else {
                Acquired.Running(JournaledRun(durable.store, journal, Snapshotting.of(durable, journal)))
            }
        }

        private fun Journal.checkProgram(hash: String) {
            if (header.programHash != hash) {
                throw ProgramMismatchException(header.runId)
            }
        }
    }
}

/** The [ProgramResult] [runId] recorded as its [output]. */
internal fun decodeOutput(
    runId: String,
    output: String,
): ProgramResult =
    try {
        programResultJson.decodeFromString(ProgramResult.serializer(), output)
    } catch (e: IllegalArgumentException) {
        throw IllegalStateException(
            "Program run $runId's recorded output is not a program result as JSON; it may have been " +
                "recorded by an earlier version of this library, which recorded the text the LLM read",
            e,
        )
    }

/** The sink of a run that takes no snapshots: it is never called. */
private object NoSnapshots : SnapshotSink {
    override fun save(
        delivered: ULong,
        bytes: ByteArray,
    ) = Unit
}

private fun reply(
    seq: Long,
    result: CallResult,
): ToolReply = ToolReply(seq.toULong(), result.toOutcome())

internal fun CallResult.toOutcome(): ToolOutcome =
    when (this) {
        is CallResult.Success -> ToolOutcome.Success(json)
        is CallResult.Failure -> ToolOutcome.Failure(message)
    }

/**
 * SHA-256 of the program text, the schemas of the tools it may call, and its [inputs]' values. A tool's schema is its
 * name and its parameters' names, whether they are required, and their types. Descriptions are left out, so rewording a
 * tool's documentation does not strand its journaled runs; renaming a tool or changing a parameter does. Neither the
 * order of [tools] nor the order of a tool's or an object's parameters changes the hash. The inputs count as the
 * program sees them, as JSON, keys in order; a program without inputs hashes as it did before inputs existed.
 */
internal fun programHash(
    code: String,
    tools: Collection<ToolDescriptor>,
    inputs: JsonObject? = null,
): String {
    val schema =
        buildJsonObject {
            put("program", code)
            put("tools", JsonArray(tools.sortedBy { it.name }.map { it.schema() }))
            if (inputs != null) put("inputs", inputs)
        }
    return MessageDigest.getInstance("SHA-256").digest(schema.toString().toByteArray()).toHexString()
}

private fun ToolDescriptor.schema(): JsonElement =
    buildJsonObject {
        put("name", name)
        put("required", requiredParameters.schema())
        put("optional", optionalParameters.schema())
    }

private fun List<ToolParameterDescriptor>.schema(): JsonElement =
    JsonArray(
        sortedBy { it.name }.map { parameter ->
            buildJsonArray {
                add(JsonPrimitive(parameter.name))
                add(parameter.type.schema())
            }
        },
    )

private fun ToolParameterType.schema(): JsonElement =
    when (this) {
        ToolParameterType.String,
        ToolParameterType.Null,
        ToolParameterType.Integer,
        ToolParameterType.Float,
        ToolParameterType.Boolean,
        -> {
            JsonPrimitive(name)
        }

        is ToolParameterType.Enum -> {
            buildJsonObject {
                put("enum", JsonArray(entries.sorted().map(::JsonPrimitive)))
            }
        }

        is ToolParameterType.List -> {
            buildJsonObject { put("items", itemsType.schema()) }
        }

        is ToolParameterType.AnyOf -> {
            buildJsonObject {
                put("anyOf", JsonArray(types.map { it.type.schema() }.sortedBy { it.toString() }))
            }
        }

        is ToolParameterType.Object -> {
            buildJsonObject {
                put("properties", properties.schema())
                put("required", JsonArray(requiredProperties.sorted().map(::JsonPrimitive)))
                put("additionalProperties", additionalProperties?.let(::JsonPrimitive) ?: JsonNull)
                put("additionalPropertiesType", additionalPropertiesType?.schema() ?: JsonNull)
            }
        }
    }
