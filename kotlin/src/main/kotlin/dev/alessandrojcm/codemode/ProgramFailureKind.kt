package dev.alessandrojcm.codemode

import kotlinx.serialization.Serializable

/**
 * What kind of error ended a program: [ProgramResult.Failure.kind]. The LLM reads it as [name], before the error's
 * message.
 *
 * The constants are the kinds psychoscript and this library give. They are not an enum: a newer psychoscript can add
 * kinds, and a tool's failure can name one of its own, so compare with the constants and expect others. A kind is
 * serialized as its [name], so a recorded result reads the same with any build.
 *
 * @property name the kind's name, such as `TimeoutExceeded`.
 */
@JvmInline
@Serializable
public value class ProgramFailureKind(
    public val name: String,
) {
    override fun toString(): String = name

    public companion object {
        /** The program isn't valid JavaScript. */
        public val PARSE_ERROR: ProgramFailureKind = ProgramFailureKind("ParseError")

        /** The program uses syntax psychoscript doesn't run. */
        public val UNSUPPORTED_SYNTAX: ProgramFailureKind = ProgramFailureKind("UnsupportedSyntax")

        /** The program made a value that can't be data, such as a circular one where JSON is needed. */
        public val INVALID_DATA_VALUE: ProgramFailureKind = ProgramFailureKind("InvalidDataValue")

        /** The program threw an exception it didn't catch. */
        public val EXECUTION_FAILURE: ProgramFailureKind = ProgramFailureKind("ExecutionFailure")

        /** The program ran longer than [CodeModeLimits.timeout]. */
        public val TIMEOUT_EXCEEDED: ProgramFailureKind = ProgramFailureKind("TimeoutExceeded")

        /** The program computed longer than [CodeModeLimits.slice] without awaiting a tool. */
        public val SLICE_EXCEEDED: ProgramFailureKind = ProgramFailureKind("SliceExceeded")

        /** The program took more steps than [CodeModeLimits.maxSteps]. */
        public val STEP_EXCEEDED: ProgramFailureKind = ProgramFailureKind("StepExceeded")

        /** The program's heap went over [CodeModeLimits.maxHeapBytes]. */
        public val MEMORY_LIMIT_EXCEEDED: ProgramFailureKind = ProgramFailureKind("MemoryLimitExceeded")

        /** The program's result is more JSON than psychoscript allows. */
        public val RESULT_LIMIT_EXCEEDED: ProgramFailureKind = ProgramFailureKind("ResultLimitExceeded")

        /** The program held more live objects than psychoscript allows. */
        public val OBJECT_LIMIT_EXCEEDED: ProgramFailureKind = ProgramFailureKind("ObjectLimitExceeded")

        /** The program held more live strings than psychoscript allows. */
        public val STRING_LIMIT_EXCEEDED: ProgramFailureKind = ProgramFailureKind("StringLimitExceeded")

        /**
         * The program made more tool calls than [CodeModeLimits.maxToolCalls] and didn't catch the refusal. A refusal
         * that leaves a `for…of` loop or a `finally` ends the program as an [EXECUTION_FAILURE] instead.
         */
        public val TOOL_CALL_LIMIT_EXCEEDED: ProgramFailureKind = ProgramFailureKind("ToolCallLimitExceeded")

        /** A host call interrupted the program instead of letting it end. */
        public val INTERRUPTED: ProgramFailureKind = ProgramFailureKind("Interrupted")

        /**
         * This library stopped the program: the code-mode call running it was cancelled, or a durable run could not
         * journal a result.
         */
        public val ABORTED: ProgramFailureKind = ProgramFailureKind("Aborted")

        /** A durable program run's replay diverged from its journal. */
        public val REPLAY_DIVERGED: ProgramFailureKind = ProgramFailureKind("ReplayDiverged")

        /**
         * An operator abandoned the durable program run with
         * [DurableRuns.abandon][dev.alessandrojcm.codemode.durable.DurableRuns.abandon].
         */
        public val ABANDONED: ProgramFailureKind = ProgramFailureKind("Abandoned")
    }
}
