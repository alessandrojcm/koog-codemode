package dev.alessandrojcm.codemode.durable

import dev.alessandrojcm.codemode.CodeModeSetupException
import kotlin.random.Random
import kotlin.time.Instant

/**
 * What a [journal][Journal] is about, written once when its program run is first claimed and never changed.
 *
 * A replay reinstalls the same [randomSeed] and [startedAt], so `Math.random`, `crypto` and `Date.now` give the
 * program the same values as the first time. `Date.now` always reads [startedAt]: a program run cannot measure elapsed
 * time.
 *
 * @property runId the program run's identity.
 * @property programHash a hash of the program text, the schemas (names, parameters and their types) of the tools it
 *   may call, and the values of its [inputs][dev.alessandrojcm.codemode.ProgramInput]; a replay of another program, of
 *   the same program against changed tools, or with other inputs, under the same run id fails with
 *   [ProgramMismatchException].
 * @property randomSeed the seed of the run's `Math.random` and `crypto`.
 * @property startedAt when the run was first claimed, to the millisecond: what `Date.now` reads throughout the run.
 *   Stores keep it as milliseconds since the Unix epoch.
 * @property codeModeToolName the name of the code-mode tool whose call ran the program, such as `run_code`; `null` for
 *   a journal written before headers recorded it, or by a store that doesn't keep it.
 */
public data class JournalHeader(
    val runId: String,
    val programHash: String,
    val randomSeed: Long,
    val startedAt: Instant,
    val codeModeToolName: String? = null,
) {
    /**
     * Which of the journals [runId] has had this is: the [randomSeed] as 16 hex digits, drawn at random when the
     * journal was created. A run id deleted with [DurableRuns.delete] and run again gets a new journal, and with it a
     * new generation, so its call keys, `<runId>:<generation>:<callIndex>`, differ from the deleted run's.
     */
    val generation: String get() = generationOf(randomSeed)
}

private const val GENERATION_RADIX = 16
private const val GENERATION_DIGITS = 16

/** [seed] as a generation: 16 hex digits. */
private fun generationOf(seed: Long): String =
    seed.toULong().toString(GENERATION_RADIX).padStart(GENERATION_DIGITS, '0')

/**
 * A generation drawn at random, for a program run outside durable mode: its call keys are
 * `<runId>:<generation>:<callIndex>` as a durable run's are, and differ from every other execution's.
 */
internal fun randomGeneration(): String = generationOf(Random.nextLong())

/**
 * One tool call of a program run and its result, as the program received it.
 *
 * @property callIndex the call's place in program order: the `n`th tool call the program made, from 0. With the run
 *   id and the journal's [generation][JournalHeader.generation] it forms the call key
 *   `<runId>:<generation>:<callIndex>`. A journal records each call index at most once.
 * @property deliveryIndex the call's place in delivery order: the `n`th result released to the program, from 0. A
 *   journal's calls have the delivery indexes `0` to `size - 1`, in order.
 * @property tool the name of the tool called.
 * @property argumentsJson the JSON object the program passed.
 * @property result what the program received.
 */
public data class RecordedCall(
    val callIndex: Long,
    val deliveryIndex: Long,
    val tool: String,
    val argumentsJson: String,
    val result: RecordedResult,
)

/** What a tool call gave the program. */
public sealed interface RecordedResult {
    /** The tool returned [json]. */
    public data class Returned(
        val json: String,
    ) : RecordedResult

    /** The program saw the call throw an `Error` with [message]: what Koog would have told the LLM. */
    public data class Threw(
        val message: String,
    ) : RecordedResult
}

/**
 * A program run's journal as a [JournalStore] holds it.
 *
 * @property header the run's header, as first written.
 * @property epoch the run's current epoch: the owner that claimed it last.
 * @property calls the recorded calls, in delivery order (delivery indexes `0` to `calls.size - 1`).
 * @property programResultJson the run's [ProgramResult][dev.alessandrojcm.codemode.ProgramResult] as JSON once it has
 *   finished, `null` until then. The store keeps it as opaque text.
 */
public data class Journal(
    val header: JournalHeader,
    val epoch: Long,
    val calls: List<RecordedCall>,
    val programResultJson: String?,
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
    public val callIndex: Long,
    detail: String,
) : IllegalStateException("Program run $runId diverged from its journal at call $callIndex: $detail")

/**
 * Durable code mode is wired so that it could not recover a program run, would recover the wrong one, or would hide a
 * stopped run from some features: Koog's `Persistence` is not installed before it, features are installed after it,
 * or the LLM gave a `run_code` call no tool-call id, or reused one. Running the agent again fails the same way, so the
 * supervisors don't retry it; fix the agent's setup instead.
 */
public class DurableCodeModeSetupException(
    message: String,
) : CodeModeSetupException(message)
