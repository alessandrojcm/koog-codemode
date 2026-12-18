package dev.alessandrojcm.codemode.durable

import dev.alessandrojcm.codemode.ffi.Determinism
import dev.alessandrojcm.codemode.ffi.ToolOutcome
import dev.alessandrojcm.codemode.ffi.ToolReply
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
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
    private val epoch = journal.epoch
    val determinism = Determinism(journal.header.seed.toULong(), journal.header.startEpochMs)

    /** The journal's records by call id: the calls replay answers. */
    private val replayed: Map<Long, JournalRecord> = journal.records.associateBy { it.callId }

    /** Serializes appends, so seqs are assigned in the order records reach the journal. */
    private val appending = Mutex()
    private var nextSeq = journal.records.size.toLong()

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
        /** The run had finished with [output]. */
        data class Finished(
            val output: String,
        ) : Acquired

        /** The run is this process's to execute, replaying its journal. */
        data class Running(
            val run: JournaledRun,
        ) : Acquired
    }

    companion object {
        /** Acquires [durable]'s run for [code] with [toolNames]. */
        suspend fun acquire(
            durable: DurableProgramRun,
            code: String,
            toolNames: Collection<String>,
        ): Acquired {
            val hash = programHash(code, toolNames)
            // Checked before acquiring too, so a mismatched program does not fence out the run's rightful owner.
            durable.store.read(durable.runId)?.checkProgram(hash)
            val header =
                JournalHeader(durable.runId, hash, Random.nextLong(), Clock.System.now().toEpochMilliseconds())
            val journal = durable.store.acquire(header, durable.epoch)
            journal.checkProgram(hash)
            val output = journal.output
            return if (output !=
                null
            ) {
                Acquired.Finished(output)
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

/** SHA-256 of the program text and the set of tool names it may call. */
internal fun programHash(
    code: String,
    toolNames: Collection<String>,
): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(code.toByteArray())
    toolNames.toSortedSet().forEach { name ->
        digest.update(0)
        digest.update(name.toByteArray())
    }
    return digest.digest().toHexString()
}
