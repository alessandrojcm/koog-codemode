package dev.alessandrojcm.codemode.durable

import dev.alessandrojcm.codemode.ProgramResult
import dev.alessandrojcm.codemode.completedCall
import dev.alessandrojcm.codemode.toJson
import kotlin.time.Instant

/**
 * Inspects, abandons and deletes durable program runs: what an operator does after a supervisor has given up on a
 * session, and what keeps [journal] from growing forever. Give it the stores the agents use.
 *
 * - [runsOf] lists a session's runs, with their journals and, once finished, their results.
 * - [abandon] ends a run that can't be recovered. It fences out the run's owner and records a
 *   [ProgramResult.Failure] of kind [ABANDONED] as its result, listing the calls its journal holds. Replaying the run,
 *   as the session's next agent run does, returns that failure to the LLM, which can write a new program for what is
 *   left, without running the old program again.
 * - [delete] removes a finished or abandoned run's journal and snapshots: running the session again then runs that
 *   program from the start, making its calls again.
 * - [deleteFinished] removes finished runs that started before a given time, as a retention policy.
 *
 * A run id is [runId]`(sessionId, toolCallId)`: the session id, with `\` and `:` escaped, then `:` and the tool-call
 * id, so [runsOf] lists exactly one session's runs, whatever its id holds.
 *
 * Abandon or delete a run only once its supervisor has stopped running its session, having given up or completed: an
 * owner still running a deleted run could write to a new run under the same id once that reaches its epoch.
 *
 * Each operation needs [JournalStore.runIds] or [JournalStore.delete]; the stores in this library implement them.
 *
 * @property journal where the runs keep their journals.
 * @property snapshots where they keep their snapshots, if they take any: deleting or abandoning a run deletes its
 *   snapshots there.
 */
public class DurableRuns(
    public val journal: JournalStore,
    public val snapshots: SnapshotStore? = null,
) {
    /** The runs of [sessionId] that have a journal, by run id. */
    public suspend fun runsOf(sessionId: String): List<DurableRun> =
        journal.runIds(runIdPrefix(sessionId)).sorted().mapNotNull { runId -> journal.read(runId)?.let(::DurableRun) }

    /**
     * Ends [runId] as abandoned, if it hasn't finished: acquires it with its next epoch, which fences out any owner
     * still running it, and records a [ProgramResult.Failure] of kind [ABANDONED] with [reason] as its message and the
     * journal's records as its [calls][ProgramResult.Failure.calls]. Then deletes its snapshots. Returns `true` if it
     * abandoned the run, and `false` if the run had finished already. Throws [IllegalStateException] if the run was
     * never acquired.
     *
     * The agent run that next executes this run gets the failure, as a failed `run_code` call the LLM reads, instead of
     * replaying the program; the session carries on from there. This does not help with [ProgramMismatchException],
     * which comes before the result is read: [delete] that run, or rerun the session under a new id.
     *
     * The epoch it takes is the run's next one, which may be above the attempt numbers a supervisor such as
     * `TemporalSupervisor` acquires with. That does no harm: an execution fenced out of a finished run still returns
     * its recorded result, here the abandoned failure.
     *
     * If the run is deleted while this abandons it, its acquire can create the run again, empty; this then finishes and
     * deletes that journal, and returns `false`, as for a run that had finished.
     */
    public suspend fun abandon(
        runId: String,
        reason: String = DEFAULT_ABANDON_REASON,
    ): Boolean {
        repeat(MAX_ABANDON_TRIES) {
            tryAbandon(runId, reason)?.let { abandoned -> return abandoned }
        }
        error(
            "Program run $runId was acquired by someone else each of the $MAX_ABANDON_TRIES times it was abandoned; " +
                "stop its supervisor first",
        )
    }

    /**
     * One try at [abandon]: `true` if it abandoned the run, `false` if the run had finished, `null` if another owner
     * acquired or finished the run between this acquire and finish.
     */
    private suspend fun tryAbandon(
        runId: String,
        reason: String,
    ): Boolean? {
        val current = checkNotNull(journal.read(runId)) { "Program run $runId was never acquired" }
        val owned = if (current.output == null) journal.acquire(current.header, epoch = null) else current
        return when {
            owned.output != null -> false

            // The run was deleted since the read and someone else started it again: not the run asked to be abandoned.
            owned.header != current.header -> false

            // Epochs only rise while a journal lives: a lower or equal one is a journal this acquire created, the run
            // having finished and been deleted since the read. Close and delete it, so that the session runs afresh.
            owned.epoch <= current.epoch -> dropRecreated(runId, owned, reason)

            else -> finishAbandoned(runId, owned, reason)
        }
    }

    /** Finishes [owned] as abandoned: `true`, or `null` if another owner acquired or finished it meanwhile. */
    private suspend fun finishAbandoned(
        runId: String,
        owned: Journal,
        reason: String,
    ): Boolean? {
        val calls = owned.records.map { record -> completedCall(record.tool, record.argsJson, record.result) }
        val result = ProgramResult.Failure(ABANDONED, reason, calls = calls)
        val finished =
            try {
                journal.finish(runId, owned.epoch, result.toJson().toString())
                true
            } catch (_: FencedOutException) {
                false
            }
        if (finished) snapshots?.delete(runId)
        return finished.takeIf { it }
    }

    /**
     * Finishes and deletes [recreated], a journal [tryAbandon]'s acquire created for a run deleted under it: `false`,
     * since the run had finished, or `null` if someone else acquired it meanwhile, which [abandon] then tries again.
     */
    private suspend fun dropRecreated(
        runId: String,
        recreated: Journal,
        reason: String,
    ): Boolean? {
        try {
            journal.finish(runId, recreated.epoch, ProgramResult.Failure(ABANDONED, reason).toJson().toString())
        } catch (_: FencedOutException) {
            return null
        }
        val _ = journal.delete(runId)
        return false
    }

    /**
     * Deletes [runId]'s journal, if the run has finished (or was [abandoned][abandon]), and its snapshots. Returns
     * `true` if it deleted the journal, and `false` if the run has none. Throws [IllegalStateException], deleting
     * nothing, if the run hasn't finished: [abandon] it first.
     *
     * The run id is then free: running the session again runs the program from the start at epoch 1, making its calls
     * again under call keys of a new [generation][JournalHeader.generation], so tools that dedupe on the call key run
     * them. Its epochs are forgotten, so an owner of the deleted run that is still running could write to the new run
     * once that reaches its epoch: delete only runs whose supervisor has given up or completed.
     */
    public suspend fun delete(runId: String): Boolean {
        val deleted = journal.delete(runId)
        snapshots?.delete(runId)
        return deleted
    }

    /**
     * Deletes every finished run that started before [startedBefore] (its [JournalHeader.startEpochMs]), of
     * [sessionId] or, if it is `null`, of every session, with its snapshots, through
     * [JournalStore.deleteFinished]. Runs that haven't finished are kept. Returns how many it deleted.
     */
    public suspend fun deleteFinished(
        startedBefore: Instant,
        sessionId: String? = null,
    ): Int {
        val deleted =
            journal.deleteFinished(sessionId?.let(::runIdPrefix).orEmpty(), startedBefore.toEpochMilliseconds())
        snapshots?.let { store -> deleted.forEach { runId -> store.delete(runId) } }
        return deleted.size
    }

    public companion object {
        /**
         * The run id durable code mode gives the program run of the `run_code` call [toolCallId] in session
         * [sessionId]: [runIdPrefix]`(sessionId)` followed by [toolCallId].
         */
        public fun runId(
            sessionId: String,
            toolCallId: String,
        ): String = runIdPrefix(sessionId) + toolCallId

        /**
         * What the run ids of [sessionId]'s program runs start with, and those of no other session: the session id
         * with `\` written `\\` and `:` written `\:`, then `:`. A session id without either character is kept as
         * it is.
         */
        public fun runIdPrefix(sessionId: String): String = sessionId.replace("\\", "\\\\").replace(":", "\\:") + ":"

        /** The [ProgramResult.Failure.kind] of an [abandoned][abandon] run. */
        public const val ABANDONED: String = "Abandoned"

        /** The message of an [abandoned][abandon] run's failure, unless the operator gives one. */
        public const val DEFAULT_ABANDON_REASON: String =
            "The program run could not be recovered and was abandoned before it finished. Write a new program for " +
                "what is left to do."

        private const val MAX_ABANDON_TRIES = 3
    }
}

/**
 * A durable program run as its [journal] holds it.
 *
 * @property journal the run's journal: its header, epoch, records and recorded output.
 */
public data class DurableRun(
    public val journal: Journal,
) {
    /** The run's id, [DurableRuns.runId] of its session and `run_code` tool-call id. */
    public val runId: String get() = journal.header.runId

    /** When the run was first acquired: what `Date.now` reads in its program. */
    public val startedAt: Instant get() = Instant.fromEpochMilliseconds(journal.header.startEpochMs)

    /** How the run ended, or `null` if it hasn't finished. */
    public val result: ProgramResult? get() = journal.output?.let { decodeOutput(runId, it) }

    /** Whether the run was [abandoned][DurableRuns.abandon]. */
    public val abandoned: Boolean get() = (result as? ProgramResult.Failure)?.kind == DurableRuns.ABANDONED
}
