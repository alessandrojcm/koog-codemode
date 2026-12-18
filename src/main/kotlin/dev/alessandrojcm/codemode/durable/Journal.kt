package dev.alessandrojcm.codemode.durable

import kotlin.random.Random

/**
 * What a [journal][Journal] is about, written once when its program run is first claimed and never changed.
 *
 * A replay reinstalls the same [seed] and [startEpochMs], so `Math.random`, `crypto` and `Date.now` give the program
 * the same values as the first time. `Date.now` always reads [startEpochMs]: a program run cannot measure elapsed time.
 *
 * @property runId the program run's identity.
 * @property programHash a hash of the program text, the schemas (names, parameters and their types) of the tools it
 *   may call, and the values of its [inputs][dev.alessandrojcm.codemode.ProgramInput]; a replay of another program, of
 *   the same program against changed tools, or with other inputs, under the same run id fails with
 *   [ProgramMismatchException].
 * @property seed the seed of the run's `Math.random` and `crypto`.
 * @property startEpochMs what `Date.now` reads throughout the run, in milliseconds since the Unix epoch.
 * @property codeModeTool the name of the code-mode tool whose call ran the program, such as `run_code`; `null` for a
 *   journal written before headers recorded it, or by a store that doesn't keep it.
 */
public data class JournalHeader(
    val runId: String,
    val programHash: String,
    val seed: Long,
    val startEpochMs: Long,
    val codeModeTool: String? = null,
) {
    /**
     * Which of the journals [runId] has had this is: the [seed] as 16 hex digits, drawn at random when the journal was
     * created. A run id deleted with [DurableRuns.delete] and run again gets a new journal, and with it a new
     * generation, so its call keys, `<runId>:<generation>:<callId>`, differ from the deleted run's.
     */
    val generation: String get() = generationOf(seed)
}

private const val GENERATION_RADIX = 16
private const val GENERATION_DIGITS = 16

/** [seed] as a generation: 16 hex digits. */
private fun generationOf(seed: Long): String =
    seed.toULong().toString(GENERATION_RADIX).padStart(GENERATION_DIGITS, '0')

/**
 * A generation drawn at random, for a program run outside durable mode: its call keys are
 * `<runId>:<generation>:<callId>` as a durable run's are, and differ from every other execution's.
 */
internal fun randomGeneration(): String = generationOf(Random.nextLong())

/**
 * One tool call's result, as the program received it.
 *
 * @property callId the call's place in program order: the `n`th host call the program made, from 0. With the run id
 *   and the journal's [generation][JournalHeader.generation] it forms the call key `<runId>:<generation>:<callId>`.
 *   A journal records each call id at most once.
 * @property seq the call's place in delivery order: the `n`th result released to the program, from 0. A journal's
 *   records have the seqs `0` to `size - 1`, in order.
 * @property tool the name of the tool called.
 * @property argsJson the JSON object the program passed.
 * @property result what the program received.
 */
public data class JournalRecord(
    val callId: Long,
    val seq: Long,
    val tool: String,
    val argsJson: String,
    val result: CallResult,
)

/** What a tool call gave the program. */
public sealed interface CallResult {
    /** The tool's result, as JSON. */
    public data class Success(
        val json: String,
    ) : CallResult

    /** The failure the program saw as a thrown `Error` with [message]: what Koog would have told the LLM. */
    public data class Failure(
        val message: String,
    ) : CallResult
}

/**
 * A program run's journal as a [JournalStore] holds it.
 *
 * @property header the run's header, as first written.
 * @property epoch the run's current epoch: the owner that claimed it last.
 * @property records the delivered results, in delivery order (`seq` `0` to `records.size - 1`).
 * @property output the run's final output once it has finished, `null` until then: its
 *   [ProgramResult][dev.alessandrojcm.codemode.ProgramResult] as JSON, which the store keeps as opaque text.
 */
public data class Journal(
    val header: JournalHeader,
    val epoch: Long,
    val records: List<JournalRecord>,
    val output: String?,
)

/**
 * A [JournalStore.recordCall] or [JournalStore.complete] carried an [epoch] that is no longer the run's current one:
 * another owner has claimed the run since, or the run has finished. The caller has lost the run and must stop; nothing
 * it does can reach the journal.
 */
public class FencedOutException(
    public val runId: String,
    public val epoch: Long,
    reason: String,
) : IllegalStateException("Program run $runId: epoch $epoch is fenced out: $reason")

/** A replay ran a program other than the one [runId]'s journal was written for. */
public class ProgramMismatchException(
    public val runId: String,
) : IllegalStateException(
        "Program run $runId was journaled for another program or tool set; " +
            "a run id must not be reused for a new program",
    )

/**
 * A replay made a call that differs from the journal's record of the same call: the program is not deterministic, or
 * its tools changed. Replay cannot continue safely.
 */
public class ReplayDivergedException(
    public val runId: String,
    public val callId: Long,
    detail: String,
) : IllegalStateException("Program run $runId diverged from its journal at call $callId: $detail")

/**
 * Durable code mode is wired so that it could not recover a program run, or would recover the wrong one: Koog's
 * `Persistence` is missing, the LLM gave a `run_code` call no tool-call id, or reused one. Running the agent again
 * fails the same way, so the supervisors don't retry it; fix the agent's setup instead.
 */
public class DurableCodeModeSetupException(
    message: String,
) : IllegalStateException(message)
