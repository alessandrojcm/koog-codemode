package dev.alessandrojcm.codemode

import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.JSONElement
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.kotlinx.toKoogJSONElement
import ai.koog.serialization.kotlinx.toKotlinxJsonElement
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.durable.CallResult
import dev.alessandrojcm.codemode.durable.DurableNode
import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.JournaledRun
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.durable.ProgramRunTally
import dev.alessandrojcm.codemode.durable.toOutcome
import dev.alessandrojcm.codemode.ffi.CodeModeRuntime
import dev.alessandrojcm.codemode.ffi.ProgramOutcome
import dev.alessandrojcm.codemode.ffi.ToolHost
import dev.alessandrojcm.codemode.ffi.ToolReply
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/**
 * Code mode's one tool, [NAME]: its argument is a JavaScript program that calls the [leaf tools][tools] as
 * `tools.<name>(args)`, so the LLM writes a whole computation once instead of making a round trip per tool call.
 *
 * It runs only inside [nodeExecuteToolsInCodeMode], which gives it the agent's environment: every call a program makes
 * goes through that environment like a call the LLM made, so the leaf tools must be in the agent's tool registry, and
 * Koog's tool events, tracing and OpenTelemetry see each one. Use [codeModeToolSelection] to show the LLM only
 * [NAME].
 *
 * The program runs in psychoscript, a confined interpreter with no file system, network, process or timers, which this
 * library carries as a native library. A failed call reaches the program as a thrown `Error` whose message is what Koog
 * would tell the LLM, which the program may catch. [limits] bound each program; see [CodeModeLimits]. By default that
 * is only a 10-second timeout of wall-clock time from the program's start, **time spent waiting for tools included**.
 * For slow tools, such as a person answering, bound the program's own computing instead with
 * [CodeModeClock.ThreadCpu] (waits then count up to ten times the timeout) or [CodeModeLimits.slice].
 *
 * Its result is a [ProgramResult]: the program's value as JSON, or the error that ended it, with what it logged. The
 * LLM reads it as [ProgramResult.render]'s text. A program that failed (it didn't parse, threw, or went over a limit)
 * is a failed tool call: [execute] throws [ProgramFailureException], Koog's features see `onToolCallFailed`, and the
 * LLM's tool result has `isError = true`. A strategy reads the result, failed or not, with [programResult] on the
 * node's results, and the value with [decodeValue], without asking the LLM.
 *
 * Calls run as children of the coroutine running [NAME], so they keep the agent's context and are cancelled with it;
 * cancelling it also ends the program. Calls the program never awaited are cancelled when it ends. Each call's
 * [MessagePart.Tool.Call] id is its call key, `<runId>:<callId>` (`<runId>:<generation>:<callId>` in a durable run),
 * which the tool also finds in its metadata under [CALL_KEY].
 *
 * With a [DurableProgramRun] in the coroutine context, the program run is durable: its tool results are journaled
 * before the program receives them, and running it again replays them. Its program hash covers the program text and
 * the schemas of [tools]. A durable run that cannot continue safely throws instead of returning an output; see
 * [DurableProgramRun].
 */
public class CodeModeTool(
    tools: List<ToolDescriptor>,
    private val limits: CodeModeLimits = CodeModeLimits(),
) : Tool<CodeModeTool.Args, ProgramResult>(typeToken<Args>(), typeToken<ProgramResult>(), NAME, describe(tools)) {
    /** Bounds programs only by [timeout], as `CodeModeLimits(timeout = timeout)` does; `null` is no limit at all. */
    public constructor(
        tools: List<ToolDescriptor>,
        timeout: Duration?,
    ) : this(tools, CodeModeLimits(timeout = timeout))

    /** [NAME]'s argument. */
    @Serializable
    public data class Args(
        @property:LLMDescription("The JavaScript program to run.")
        val code: String,
    )

    private val tools = tools.toList()
    private val toolNames = tools.map { it.name }

    /**
     * Runs [args]' program and returns its [ProgramResult.Success]. If the program failed, throws
     * [ProgramFailureException] with its [ProgramResult.Failure] instead, so that Koog reports the call as failed.
     */
    override suspend fun execute(args: Args): ProgramResult {
        val environment =
            checkNotNull(currentCoroutineContext()[CodeModeEnvironment]) {
                "$NAME runs only through nodeExecuteToolsInCodeMode, which gives it the agent's environment"
            }.environment
        val durable = currentCoroutineContext()[DurableProgramRun]
        val result =
            if (durable == null) {
                runProgram(args.code, environment, journal = null)
            } else {
                runDurably(args.code, environment, durable)
            }
        if (result is ProgramResult.Failure) throw ProgramFailureException(result)
        return result
    }

    /** The result as the LLM reads it: see [ProgramResult.render]. */
    override fun encodeResultToString(
        result: ProgramResult,
        serializer: JSONSerializer,
    ): String = result.render()

    // The result is encoded with this library's JSON rather than the agent's serializer, so that ProgramResult's JSON
    // is the same for every agent, and programResult() reads it back.
    override fun encodeResult(
        result: ProgramResult,
        serializer: JSONSerializer,
    ): JSONElement = result.toJson().toKoogJSONElement()

    override fun decodeResult(
        rawResult: JSONElement,
        serializer: JSONSerializer,
    ): ProgramResult = ProgramResult.of(rawResult)

    /**
     * Runs [code] durably as [durable], or returns its recorded result if it has finished. Reports how it ended to the
     * [DurableNode] running it, if any, which also learns of a failure that must stop the agent run. A program that
     * failed is a result here, not such a failure.
     */
    private suspend fun runDurably(
        code: String,
        environment: AIAgentEnvironment,
        durable: DurableProgramRun,
    ): ProgramResult {
        val tally = ProgramRunTally(durable.runId)
        val outcome = outcomeOf { runDurably(code, environment, durable, tally) }
        val failure = outcome.exceptionOrNull()
        if (failure !is CancellationException) {
            val report = tally.report(failure)
            if (report.recovered) logger.info { report.describe() }
            currentCoroutineContext()[DurableNode]?.ended(report)
        }
        return outcome.getOrThrow()
    }

    private suspend fun runDurably(
        code: String,
        environment: AIAgentEnvironment,
        durable: DurableProgramRun,
        tally: ProgramRunTally,
    ): ProgramResult =
        when (val acquired = JournaledRun.acquire(durable, code, tools)) {
            is JournaledRun.Acquired.Finished -> {
                tally.finishedEpoch = acquired.epoch
                acquired.result
            }

            is JournaledRun.Acquired.Running -> {
                tally.run = acquired.run
                runProgram(code, environment, acquired.run).also {
                    acquired.run.finish(it)
                }
            }
        }

    /**
     * Runs [code], its calls going through [environment], and through [journal] if the run is durable. A failure to
     * journal ends the run at once and is thrown here, rather than reaching the program.
     *
     * A failure lists the calls that completed: the journal's records for a durable run, so that a replay, which may
     * resume from a snapshot without making the calls behind it again, lists the same calls as the first execution.
     */
    private suspend fun runProgram(
        code: String,
        environment: AIAgentEnvironment,
        journal: JournaledRun?,
    ): ProgramResult =
        // A runtime per run: it is cheap to make, and its host is bound to this run's scope.
        supervisorScope {
            val fatal = CompletableDeferred<Throwable>()
            val running = limits.maxConcurrentToolCalls?.let { Semaphore(it) }
            val completed = ConcurrentLinkedQueue<ProgramResult.Call>()
            val host =
                ScopedToolHost(this, fatal.takeIf { journal != null }) { callKey, name, argsJson ->
                    // Only calls that run take a permit: a durable run's replayed calls don't run their tool.
                    val live =
                        suspend {
                            if (running == null) {
                                environment.callTool(callKey, name, argsJson)
                            } else {
                                running.withPermit { environment.callTool(callKey, name, argsJson) }
                            }
                        }
                    if (journal == null) {
                        val result = live()
                        completed += completedCall(name, argsJson, result)
                        ToolReply(seq = null, result.toOutcome())
                    } else {
                        // After a failure no call may run: its effect could not be journaled.
                        if (fatal.isCompleted) throw fatal.await()
                        journal.call(callKey, name, argsJson, live)
                    }
                }
            CodeModeRuntime(toolNames, host, limits.runtimeLimits(), journal?.determinism).use { runtime ->
                val abortOnFailure =
                    launch {
                        val _ = fatal.await()
                        runtime.abort()
                    }
                val outcome = journal?.execute(runtime, code) ?: runtime.abortingOnCancel { execute(code, null) }
                abortOnFailure.cancel()
                coroutineContext.cancelChildren()
                if (fatal.isCompleted) throw fatal.await()
                val calls = if (outcome.error == null) emptyList() else journal?.completedCalls() ?: completed.toList()
                outcome.toResult(limits, calls)
            }
        }

    public companion object {
        /** The tool's name, as the LLM sees it. */
        public const val NAME: String = "run_code"

        /**
         * The key under which a tool a program calls finds its call key in its [ToolCallMetadata] (read it with
         * [callKeyOf]). Koog's [MessagePart.Tool.Call] for the call has it as its id too.
         *
         * In a durable program run the call key is `<runId>:<generation>:<callId>`: the run id, the
         * [generation][dev.alessandrojcm.codemode.durable.JournalHeader.generation] of its journal, and the call's
         * place in program order. Recovery runs the call that was in flight when the run died again, with the same call
         * key, so a tool with side effects dedupes on it, with a
         * [CallKeyLedger][dev.alessandrojcm.codemode.durable.CallKeyLedger] for example. Four rules apply:
         * - **Return the original result.** A call key seen before must get the result the first call returned, not
         *   just skip the effect: otherwise the recovered program may take another path, or diverge from its journal.
         * - **Only a [ai.koog.agents.core.tools.ToolBase] sees the key.** Koog passes the call's metadata to
         *   `ToolBase.execute(args, metadata)`; `@Tool` methods of a `ToolSet` and [Tool] subclasses don't receive it,
         *   so they can't dedupe.
         * - **A crash between the effect and its record repeats the effect.** They are two steps unless the tool's
         *   storage writes both in one transaction.
         * - **The key is stable only in durable code mode.** It takes `DurableCodeMode` installed with a shared
         *   journal store, Koog's `Persistence` restoring the LLM response that made the `run_code` call, and the same
         *   session id. Without `DurableCodeMode` each execution gets a random run id, so no key ever repeats. A run
         *   deleted with [DurableRuns.delete][dev.alessandrojcm.codemode.durable.DurableRuns.delete] and run again
         *   gets a new generation, so its calls run again rather than matching the deleted run's.
         */
        public const val CALL_KEY: String = "koog.codemode.callKey"

        /**
         * The call key [metadata] carries under [CALL_KEY], or `null` if it has none: the call didn't come from a
         * code-mode program.
         */
        public fun callKeyOf(metadata: ToolCallMetadata): String? = metadata[CALL_KEY] as? String

        /** [CodeModeLimits]' default timeout: wall-clock time from the program's start, tool waits included. */
        public val DEFAULT_TIMEOUT: Duration = CodeModeLimits.DEFAULT_TIMEOUT
    }
}

private val logger = KotlinLogging.logger {}

private fun ProgramRunReport.describe(): String {
    val acquired = epoch?.let { "at epoch $it" }.orEmpty()
    val failed = failure?.let { ", then failed: $it" }.orEmpty()
    return if (returnedRecordedOutput) {
        "Program run $runId had finished; returned its recorded output $acquired"
    } else {
        val snapshot = resumedFromSnapshot?.let { " from a snapshot after $it results," }.orEmpty()
        "Program run $runId resumed $acquired:$snapshot replayed $replayedCalls calls from its journal, " +
            "ran $liveCalls live$failed"
    }
}

/**
 * Runs a program's call as the agent runs the LLM's: decoded, executed, encoded and reported to Koog's features by the
 * environment. The call's id is its [callKey], which the tool also finds in its metadata under [CodeModeTool.CALL_KEY].
 * The program receives the tool's result JSON, or a failure with what the LLM would read.
 */
private suspend fun AIAgentEnvironment.callTool(
    callKey: String,
    name: String,
    argsJson: String,
): CallResult {
    val call = MessagePart.Tool.Call(id = callKey, tool = name, args = argsJson)
    val result = executeTool(call, ToolCallMetadata.of(CodeModeTool.CALL_KEY to callKey))
    if (result.resultKind !is ToolResultKind.Success) {
        return CallResult.Failure(result.output)
    }
    return CallResult.Success(result.result?.toKotlinxJsonElement()?.toString() ?: "null")
}

/**
 * Runs [run], one of this runtime's runs, ending it when the caller is cancelled: the native run does not notice the
 * coroutine awaiting it being cancelled, so this aborts it and waits for it to stop. Aborting a run that has finished
 * does nothing.
 */
internal suspend fun <T> CodeModeRuntime.abortingOnCancel(run: suspend CodeModeRuntime.() -> T): T =
    coroutineScope {
        val running = async { run() }
        try {
            running.await()
        } finally {
            abort()
        }
    }

/**
 * Runs each call in [scope] instead of where UniFFI calls [call]: a `GlobalScope` coroutine of its own, which here only
 * waits. In a supervisor scope a failed call fails only its own `await`, which UniFFI hands to the program. If
 * [failures] is not null, a call that fails other than by cancellation also completes it.
 */
private class ScopedToolHost(
    private val scope: CoroutineScope,
    private val failures: CompletableDeferred<Throwable>?,
    private val invoke: suspend (callKey: String, name: String, argsJson: String) -> ToolReply,
) : ToolHost {
    override suspend fun call(
        callKey: String,
        name: String,
        argsJson: String,
    ): ToolReply {
        val running = scope.async { invoke(callKey, name, argsJson) }
        if (failures != null) {
            val _ =
                running.invokeOnCompletion { cause ->
                    if (cause != null && cause !is CancellationException) {
                        val _ = failures.complete(cause)
                    }
                }
        }
        return running.await()
    }
}

/**
 * The program's [ProgramResult]. An error from one of [limits] names the limit and its value, and lists the [calls]
 * that completed.
 */
private fun ProgramOutcome.toResult(
    limits: CodeModeLimits,
    calls: List<ProgramResult.Call>,
): ProgramResult {
    val failure = error
    return if (failure == null) {
        ProgramResult.Success(Json.parseToJsonElement(valueJson ?: "null"), logs)
    } else {
        ProgramResult.Failure(failure.kind, failure.message, limits.describe(failure.kind), logs, calls)
    }
}

private fun describe(tools: List<ToolDescriptor>): String =
    buildString {
        appendLine(
            "Runs a JavaScript program and returns its completion value as JSON; top-level `await` and `return` work.",
        )
        appendLine(
            "The program has no I/O. It reaches the outside only through these async functions, each taking one " +
                "object of named arguments:",
        )
        tools.forEach { tool -> appendLine(tool.signature()) }
        append(
            "Write one program for the whole task, running independent calls together with `Promise.all`. " +
                "A tool's error is thrown in the program. `console.log` output is returned too, even if the program " +
                "fails; a failed program's result also lists the tool calls that completed before it failed.",
        )
    }

private fun ToolDescriptor.signature(): String {
    val parameters =
        requiredParameters.map { "${it.name}: ${it.type.typeScript()}" } +
            optionalParameters.map { "${it.name}?: ${it.type.typeScript()}" }
    val arguments = if (parameters.isEmpty()) "" else parameters.joinToString(prefix = "{ ", postfix = " }")
    val parameterDocs =
        (requiredParameters + optionalParameters)
            .filter { it.description.isNotBlank() }
            .joinToString("") { "\n    ${it.name}: ${it.description}" }
    return "- tools.$name($arguments): $description$parameterDocs"
}

private fun ToolParameterType.typeScript(): String =
    when (this) {
        ToolParameterType.String -> "string"
        ToolParameterType.Null -> "null"
        ToolParameterType.Integer, ToolParameterType.Float -> "number"
        ToolParameterType.Boolean -> "boolean"
        is ToolParameterType.Enum -> entries.joinToString(" | ") { "\"$it\"" }
        is ToolParameterType.List -> "Array<${itemsType.typeScript()}>"
        is ToolParameterType.AnyOf -> types.joinToString(" | ") { it.type.typeScript() }
        is ToolParameterType.Object -> properties.joinToString(prefix = "{ ", postfix = " }") { it.field(this) }
    }

private fun ToolParameterDescriptor.field(owner: ToolParameterType.Object): String {
    val optional = if (name in owner.requiredProperties) "" else "?"
    return "$name$optional: ${type.typeScript()}"
}
