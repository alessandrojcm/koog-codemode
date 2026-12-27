package dev.alessandrojcm.codemode

import dev.alessandrojcm.codemode.ffi.RuntimeClock
import dev.alessandrojcm.codemode.ffi.RuntimeLimits
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What [CodeModeTool] bounds each program by. Every limit is optional: `null` is no limit. A program that goes over one
 * fails, and the LLM reads the limit's error kind, then on a line of its own the limit's name here and its value:
 * `TimeoutExceeded: Execution timed out after 10000ms.` and `Limit: timeout = 10s, wall-clock time with tool waits
 * included.`
 *
 * - [timeout] (`TimeoutExceeded`) is the longest a program may run, counted by [clock]. Under the default,
 *   [CodeModeClock.Wall], that is wall-clock time from the program's start, **time spent waiting for tools
 *   included**: a program whose tools are slow, such as a person answering, gets [timeout] in total. To bound only the
 *   program's own computing, use [CodeModeClock.ThreadCpu], under which waits count only up to ten times [timeout],
 *   or set [slice] and a larger or `null` [timeout].
 * - [slice] (`SliceExceeded`) is the longest a program may compute without awaiting a tool, counted by [clock] from its
 *   start or from the last tool result it received. It stops `while (true) {}` quickly whatever the tools cost, but
 *   not a loop that keeps calling tools: it bounds each stretch of computing, not the run.
 * - [maxSteps] (`StepExceeded`) is the most interpreter steps a program may take (a step per loop iteration, function
 *   call and job, plus what built-ins spend): a bound on its work that does not depend on the machine.
 * - [maxHeapBytes] (`MemoryLimitExceeded`) is the most bytes the program's heap may hold, in psychoscript's size model.
 * - [maxToolCalls] (`ToolCallLimitExceeded`) is the most tool calls a program may make. A call past it throws in the
 *   program without running; uncaught, it ends the program with that kind. A refusal that leaves a `for…of` loop or a
 *   `finally` on the way ends it as an `ExecutionFailure` with the same message: psychoscript treats those as handlers
 *   that received it.
 * - [maxConcurrentToolCalls] is the most tool calls that run at once; a program's further calls wait for one to
 *   finish. Waiting counts against [timeout] like any other wait on a tool.
 *
 * In a durable program run ([DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode]) limits are not part
 * of the program hash: they change when a program is stopped, not what it does. [maxToolCalls] counts every call the
 * run makes, including those it replays from its journal, so a resumed run can't go past it. [maxSteps] is kept across
 * a snapshot. A replay under limits lower than those the run was journaled with may stop earlier than the original, or
 * diverge from its journal.
 */
public data class CodeModeLimits(
    val timeout: Duration? = DEFAULT_TIMEOUT,
    val clock: CodeModeClock = CodeModeClock.Wall,
    val slice: Duration? = null,
    val maxSteps: Long? = null,
    val maxHeapBytes: Long? = null,
    val maxToolCalls: Int? = null,
    val maxConcurrentToolCalls: Int? = null,
) {
    init {
        timeout?.let { requireMilliseconds("timeout", it) }
        slice?.let { requireMilliseconds("slice", it) }
        maxSteps?.let { require(it > 0) { "maxSteps must be positive, was $it" } }
        maxHeapBytes?.let { require(it > 0) { "maxHeapBytes must be positive, was $it" } }
        maxToolCalls?.let { require(it >= 0) { "maxToolCalls must not be negative, was $it" } }
        maxConcurrentToolCalls?.let { require(it > 0) { "maxConcurrentToolCalls must be positive, was $it" } }
    }

    /** What the limit behind diagnostic [kind] is set to, for the LLM to read after the error; `null` if none. */
    internal fun describe(kind: ProgramFailureKind): String? =
        with(ProgramFailureKind) {
            when (kind) {
                TIMEOUT_EXCEEDED -> timeout?.let { "timeout = $it, ${clock.counts}" }
                SLICE_EXCEEDED -> slice?.let { "slice = $it of computing between two tool results, ${clock.counts}" }
                STEP_EXCEEDED -> maxSteps?.let { "maxSteps = $it" }
                MEMORY_LIMIT_EXCEEDED -> maxHeapBytes?.let { "maxHeapBytes = $it" }
                TOOL_CALL_LIMIT_EXCEEDED -> maxToolCalls?.let { "maxToolCalls = $it per program" }
                else -> null
            }
        }

    internal fun runtimeLimits(): RuntimeLimits =
        RuntimeLimits(
            timeoutMs = timeout?.inWholeMilliseconds?.toULong(),
            clock = clock.runtime,
            sliceMs = slice?.inWholeMilliseconds?.toULong(),
            maxSteps = maxSteps?.toULong(),
            maxHeapBytes = maxHeapBytes?.toULong(),
            maxToolCalls = maxToolCalls?.toULong(),
        )

    public companion object {
        /** The default [timeout]. */
        public val DEFAULT_TIMEOUT: Duration = 10.seconds
    }
}

/** What [CodeModeLimits.timeout] and [CodeModeLimits.slice] count. */
public enum class CodeModeClock(
    internal val runtime: RuntimeClock,
    internal val counts: String,
) {
    /** Wall-clock time from the program's start; time spent waiting for tools counts in full. */
    Wall(RuntimeClock.WALL, "wall-clock time with tool waits included"),

    /**
     * The CPU time of the threads running the program, so a loaded machine never times a program out. Waiting for a
     * tool uses no CPU time, so waits count on the wall clock instead, up to ten times the limit: with a 10-second
     * timeout, a program may compute for 10 seconds and wait for tools for up to about 100. On a platform with no
     * thread CPU clock it is the wall clock.
     */
    ThreadCpu(RuntimeClock.THREAD_CPU, "CPU time, with tool waits allowed up to ten times the limit"),
}

private fun requireMilliseconds(
    name: String,
    value: Duration,
) = require(value >= 1.milliseconds) { "$name must be at least 1ms, was $value" }
