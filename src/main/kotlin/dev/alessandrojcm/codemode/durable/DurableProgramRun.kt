package dev.alessandrojcm.codemode.durable

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import dev.alessandrojcm.codemode.ffi.Determinism
import dev.alessandrojcm.codemode.ffi.ToolOutcome
import dev.alessandrojcm.codemode.ffi.ToolReply
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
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
 * finished returns its recorded output without running at all. `Math.random`, `crypto` and `Date.now` come from the
 * journal's header, so they give the same values on replay; `Date.now` never advances during a run.
 *
 * Each execution acquires the run with a new epoch, fencing out any earlier owner: [epoch] `null` takes the next one,
 * while a supervisor that numbers its attempts passes the attempt number (see [JournalStore.acquire]).
 *
 * The run fails, instead of handing the program an error, when the journal cannot be written ([FencedOutException]
 * or the store's own failure), when [runId]'s journal belongs to another program ([ProgramMismatchException]), or when
 * the replay diverges from the journal ([ReplayDivergedException]). A call that was running when a run died runs again
 * on replay: tools see the call key in their metadata (see
 * [CodeModeTool.CALL_KEY][dev.alessandrojcm.codemode.CodeModeTool.CALL_KEY]) and must dedupe on it to apply an effect
 * only once.
 */
public class DurableProgramRun(
    public val store: JournalStore,
    public val runId: String,
    public val epoch: Long? = null,
) : AbstractCoroutineContextElement(DurableProgramRun) {
    /** The key of [DurableProgramRun] in a coroutine context. */
    public companion object Key : CoroutineContext.Key<DurableProgramRun>
}

/** A durable program run this process owns, from its acquisition until it finishes. */
internal class JournaledRun private constructor(
    private val store: JournalStore,
    journal: Journal,
) {
    val runId: String = journal.header.runId

    /** The epoch this process acquired the run with. */
    val epoch: Long = journal.epoch
    val determinism = Determinism(journal.header.seed.toULong(), journal.header.startEpochMs)

    /** The journal's records by call id: the calls replay answers. */
    private val replayed: Map<Long, JournalRecord> = journal.records.associateBy { it.callId }

    /** Serializes appends, so seqs are assigned in the order records reach the journal. */
    private val appending = Mutex()
    private var nextSeq = journal.records.size.toLong()

    private val replayedCalls = AtomicInteger()
    private val liveCalls = AtomicInteger()

    /** How many calls the journal has answered so far, without running them. */
    val replayedCount: Int get() = replayedCalls.get()

    /** How many calls have run live and been appended so far. */
    val liveCount: Int get() = liveCalls.get()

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
     * result may be released to the program, with its seq. Throws when the run must stop.
     */
    suspend fun call(
        callKey: String,
        tool: String,
        argsJson: String,
        live: suspend () -> CallResult,
    ): ToolReply {
        val callId = callIdOf(callKey)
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
        val result = live()
        val seq =
            appending.withLock {
                val seq = nextSeq
                store.append(runId, epoch, JournalRecord(callId, seq, tool, argsJson, result))
                nextSeq = seq + 1
                seq
            }
        val _ = liveCalls.incrementAndGet()
        return reply(seq, result)
    }

    suspend fun finish(output: String) = store.finish(runId, epoch, output)

    private fun callIdOf(callKey: String): Long {
        val prefix = "$runId:"
        check(callKey.startsWith(prefix)) { "Call key $callKey does not belong to program run $runId" }
        return callKey.removePrefix(prefix).toLong()
    }

    /** What acquiring a run found. */
    sealed interface Acquired {
        /** The run had finished with [output]; acquiring it raised its epoch to [epoch]. */
        data class Finished(
            val output: String,
            val epoch: Long,
        ) : Acquired

        /** The run is this process's to execute, replaying its journal. */
        data class Running(
            val run: JournaledRun,
        ) : Acquired
    }

    companion object {
        /** Acquires [durable]'s run for [code] with [tools]. */
        suspend fun acquire(
            durable: DurableProgramRun,
            code: String,
            tools: Collection<ToolDescriptor>,
        ): Acquired {
            val hash = programHash(code, tools)
            // Checked before acquiring too, so a mismatched program does not fence out the run's rightful owner.
            durable.store.read(durable.runId)?.checkProgram(hash)
            val header =
                JournalHeader(durable.runId, hash, Random.nextLong(), Clock.System.now().toEpochMilliseconds())
            val journal = durable.store.acquire(header, durable.epoch)
            journal.checkProgram(hash)
            val output = journal.output
            return if (output != null) {
                Acquired.Finished(output, journal.epoch)
            } else {
                Acquired.Running(JournaledRun(durable.store, journal))
            }
        }

        private fun Journal.checkProgram(hash: String) {
            if (header.programHash != hash) {
                throw ProgramMismatchException(header.runId)
            }
        }
    }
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
 * SHA-256 of the program text and the schemas of the tools it may call: each tool's name and its parameters' names,
 * whether they are required, and their types. Descriptions are left out, so rewording a tool's documentation does
 * not strand its journaled runs; renaming a tool or changing a parameter does. Neither the order of [tools] nor the
 * order of a tool's or an object's parameters changes the hash.
 */
internal fun programHash(
    code: String,
    tools: Collection<ToolDescriptor>,
): String {
    val schema =
        buildJsonObject {
            put("program", code)
            put("tools", JsonArray(tools.sortedBy { it.name }.map { it.schema() }))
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
