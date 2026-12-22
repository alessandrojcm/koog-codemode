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
import dev.alessandrojcm.codemode.outcomeOf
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
import kotlinx.serialization.serializer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Makes the program run a [CodeModeTool][dev.alessandrojcm.codemode.CodeModeTool] executes in this coroutine context
 * durable, as [DurableCodeMode] describes: each tool result is appended to [runId]'s journal in [store] before the
 * program receives it, and running the same program under the same [runId] again replays the journal. [DurableCodeMode]
 * puts one in the context of each code-mode call; tests put one there directly.
 *
 * @property store the journal.
 * @property runId the program run's identity, unique per `run_code` call.
 * @property epoch the epoch to claim the run with; `null` takes the next one.
 * @property snapshots where the run's snapshots go; `null` takes none, and recovery always replays the whole journal.
 * @property snapshotEvery how many results are delivered before the run asks for the next snapshot; must be positive.
 */
internal class DurableProgramRun(
    val store: JournalStore,
    val runId: String,
    val epoch: Long? = null,
    val snapshots: SnapshotStore? = null,
    val snapshotEvery: Int = DurableCodeMode.DEFAULT_SNAPSHOT_EVERY,
) : AbstractCoroutineContextElement(DurableProgramRun) {
    init {
        require(snapshotEvery > 0) { "snapshotEvery must be positive, was $snapshotEvery" }
    }

    /** The key of [DurableProgramRun] in a coroutine context. */
    companion object Key : CoroutineContext.Key<DurableProgramRun>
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

    /** The epoch this process claimed the run with. */
    val epoch: Long = journal.epoch
    val determinism = Determinism(journal.header.randomSeed.toULong(), journal.header.startedAt.toEpochMilliseconds())

    /** The journal's records by call id: the calls replay answers. */
    private val replayed: Map<Long, RecordedCall> = journal.calls.associateBy { it.callIndex }

    /** The journal's records as claimed, by seq. */
    private val records: List<RecordedCall> = journal.calls

    /** Serializes appends, so seqs are assigned in the order records reach the journal. */
    private val appending = Mutex()

    /** How many records the journal holds: read without [appending] when a snapshot is saved. */
    @Volatile
    private var nextSeq = journal.calls.size.toLong()

    /** The records this process appended, in seq order, guarded by [appending]. */
    private val appended = mutableListOf<RecordedCall>()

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
        journal.calls.forEachIndexed { index, record ->
            check(record.deliveryIndex == index.toLong()) {
                "Program run $runId's journal is corrupt: record $index has seq ${record.deliveryIndex}"
            }
        }
        check(replayed.size == journal.calls.size) {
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
        live: suspend () -> RecordedResult,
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
        // A failure, which ends the run, is the reply too: the same call made again after a snapshot ends with it.
        val outcome = outcomeOf { answer(callId, tool, argsJson, live) }
        val _ = outcome.fold(made.reply::complete, made.reply::completeExceptionally)
        return outcome.getOrThrow()
    }

    private suspend fun answer(
        callId: Long,
        tool: String,
        argsJson: String,
        live: suspend () -> RecordedResult,
    ): ToolReply {
        val recorded = replayed[callId]
        if (recorded != null) {
            if (recorded.tool != tool || recorded.argumentsJson != argsJson) {
                throw ReplayDivergedException(
                    runId,
                    callId,
                    "the journal has ${recorded.tool}(${recorded.argumentsJson}), the program called $tool($argsJson)",
                )
            }
            val _ = replayedCalls.incrementAndGet()
            return reply(recorded.deliveryIndex, recorded.result)
        }
        val _ = startedCalls.incrementAndGet()
        val result = live()
        val seq =
            appending.withLock {
                val seq = nextSeq
                val record = RecordedCall(callId, seq, tool, argsJson, result)
                store.recordCall(runId, epoch, record)
                appended += record
                nextSeq = seq + 1
                seq
            }
        val _ = liveCalls.incrementAndGet()
        return reply(seq, result)
    }

    /**
     * Runs [code] in [runtime] as this run, with the globals [bindingsJson] binds: from the start, replaying the
     * journal, or from the snapshot chosen when it was claimed, taking snapshots as it goes. Aborts the native run if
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
        return ReplayDivergedException(runId, record.callIndex, detail)
    }

    /**
     * The calls the journal holds now, in delivery order: those claimed with it and those this process appended. Call
     * it once the program has ended.
     */
    suspend fun completedCalls(): List<ProgramResult.Call> =
        appending.withLock { (records + appended).map { completedCall(it.tool, it.argumentsJson, it.result) } }

    /** Records the run's [result] as its output, in JSON, and deletes its snapshots. */
    suspend fun complete(result: ProgramResult) {
        store.complete(runId, epoch, result.toJson().toString())
        snapshotting?.deleteAll()
    }

    private fun callIdOf(callKey: String): Long {
        val prefix = "$keyPrefix:"
        check(callKey.startsWith(prefix)) { "Call key $callKey does not belong to program run $runId" }
        return callKey.removePrefix(prefix).toLong()
    }

    /** What claiming a run found. */
    sealed interface Claimed {
        /**
         * The run had finished with [result]. Claiming it raised its epoch to [epoch]; or, if the claim was fenced
         * out, [epoch] is the run's current one.
         */
        data class Finished(
            val result: ProgramResult,
            val epoch: Long,
        ) : Claimed

        /** The run is this process's to execute, replaying its journal. */
        data class Running(
            val run: JournaledRun,
        ) : Claimed
    }

    companion object {
        /** Claims [durable]'s run for [code] with [tools] and [inputs], run by code-mode tool [codeModeTool]. */
        suspend fun claim(
            durable: DurableProgramRun,
            code: String,
            tools: Collection<ToolDescriptor>,
            inputs: JsonObject?,
            codeModeTool: String,
        ): Claimed {
            val hash = programHash(code, tools, inputs)
            // Checked before claiming too, so a mismatched program does not fence out the run's rightful owner.
            durable.store.read(durable.runId)?.checkProgram(hash)
            // To the millisecond, as stores keep it, so the header read back equals this one.
            val startedAt = Instant.fromEpochMilliseconds(Clock.System.now().toEpochMilliseconds())
            val header = JournalHeader(durable.runId, hash, Random.nextLong(), startedAt, codeModeTool)
            val journal =
                try {
                    durable.store.claim(header, durable.epoch)
                } catch (fenced: FencedOutException) {
                    // A finished run takes no more writes, so its output is safe to return to an owner whose epoch is
                    // too low: an attempt numbered by a supervisor after an operator abandoned the run, for example.
                    durable.store.read(durable.runId)?.takeIf { it.programResultJson != null } ?: throw fenced
                }
            journal.checkProgram(hash)
            val output = journal.programResultJson
            return if (output != null) {
                Claimed.Finished(decodeOutput(durable.runId, output), journal.epoch)
            } else {
                Claimed.Running(JournaledRun(durable.store, journal, Snapshotting.of(durable, journal)))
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
        programResultJson.decodeFromString(serializer<ProgramResult>(), output)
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
    result: RecordedResult,
): ToolReply = ToolReply(seq.toULong(), result.toOutcome())

internal fun RecordedResult.toOutcome(): ToolOutcome =
    when (this) {
        is RecordedResult.Returned -> ToolOutcome.Success(json)
        is RecordedResult.Threw -> ToolOutcome.Failure(message)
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
