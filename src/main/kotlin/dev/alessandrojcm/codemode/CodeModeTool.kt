package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.context.feature
import ai.koog.agents.core.agent.tools.agentContext
import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.JSONElement
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.kotlinx.toKoogJSONElement
import ai.koog.serialization.kotlinx.toKotlinxJsonElement
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.DurableRuns
import dev.alessandrojcm.codemode.durable.JournaledRun
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.durable.ProgramRunReporter
import dev.alessandrojcm.codemode.durable.ProgramRunTally
import dev.alessandrojcm.codemode.durable.RecordedResult
import dev.alessandrojcm.codemode.durable.randomGeneration
import dev.alessandrojcm.codemode.durable.toOutcome
import dev.alessandrojcm.codemode.ffi.CodeModeRuntime
import dev.alessandrojcm.codemode.ffi.ProgramOutcome
import dev.alessandrojcm.codemode.ffi.ToolHost
import dev.alessandrojcm.codemode.ffi.ToolReply
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random

/**
 * A code-mode tool, `run_code` unless [name] says otherwise: its argument is a JavaScript program that calls the
 * [leaf tools][tools] as `tools.<name>(args)`, so the LLM writes a whole computation once instead of making a round
 * trip per tool call.
 *
 * Its description lists each tool as a TypeScript-like signature, such as
 * `- tools.plus({ a: number, b: number }): Promise<number> // Adds two numbers.`, with a line for each described
 * argument. The result type comes from the serializer of the tool's [ToolBase.resultType], as Koog's default JSON
 * encodes it: a type without a serializer, or whose shape is known only at run time (a `JsonElement`, an open
 * polymorphic or contextual type), is `unknown`, and objects nested more than three deep are `object`. A tool that
 * overrides [ToolBase.encodeResult] to return another shape is still described by its result type.
 *
 * It runs in any node that executes tools through the agent's environment, as Koog's `nodeExecuteTools` and
 * `subgraphWithTask` do: Koog gives every tool call the agent's context, and every call a program makes goes through
 * that context's environment like a call the LLM made. So the leaf tools must be in the agent's tool registry
 * ([toolRegistry] holds them with this tool), and Koog's tool events, tracing and OpenTelemetry see each one. Called
 * outside an agent run, it throws [IllegalStateException].
 *
 * An agent may have several code-mode tools, each with its own [name] and leaf tools, so that each subgraph's programs
 * call only the tools it allows; show each subgraph's LLM its own with [codeModeToolSelection] or [subgraphWithCodeMode].
 *
 * The program runs in psychoscript, a confined interpreter with no file system, network, process or timers, which this
 * library carries as a native library. A failed call reaches the program as a thrown `Error` whose message is what Koog
 * would tell the LLM, which the program may catch; if the tool could not take the arguments, the message says how they
 * don't match its signature instead, naming each missing, mistyped or unknown argument by its path and expected type,
 * such as `tools.plus({ a: number, b: number }) was called with arguments that don't match its signature: "b" must be
 * number, got "two" (string).` A program that calls a tool that doesn't exist fails with a message listing the tools
 * that do. [limits] bound each program; see [CodeModeLimits]. By default that is only a 10-second timeout of
 * wall-clock time from the program's start, **time spent waiting for tools included**.
 * For slow tools, such as a person answering, bound the program's own computing instead with
 * [CodeModeClock.ThreadCpu] (waits then count up to ten times the timeout) or [CodeModeLimits.slice].
 *
 * Its result is a [ProgramResult]: the program's value as JSON, or the error that ended it, with what it logged. The
 * LLM reads it as [ProgramResult.render]'s text. A program that failed (it didn't parse, threw, or went over a limit)
 * is a failed tool call: [execute] throws [ProgramFailureException], Koog's features see `onToolCallFailed`, and the
 * LLM's tool result has `isError = true`, with the rendered failure as Koog's error message. A strategy reads the
 * result, failed or not, with [programResult] on the node's results, and the value with [decodeValue], without asking
 * the LLM.
 *
 * Calls run as children of the coroutine running this tool, so they keep the agent's context and are cancelled with it;
 * cancelling it also ends the program. Calls the program never awaited are cancelled when it ends. Each call's
 * [MessagePart.Tool.Call] id is its call key, `<runId>:<generation>:<callIndex>`, which the tool reads from its
 * metadata with [callKeyOf], and where the call came from with [programCallOf]. With [CodeModeTracing] or
 * [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode] installed, the run id comes from this call's
 * tool-call id, and the calls' events and OpenTelemetry spans sit below this call's: see [CodeModeTracing].
 *
 * [inputs] are values a program reads as `inputs.<name>` instead of the LLM writing them into it, such as a document
 * the agent was given; see [ProgramInput]. The description lists them with their types.
 *
 * With [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode] installed, every call of every code-mode
 * tool is a durable program run: its tool results are journaled before the program receives them, and running it again
 * replays them. Its program hash covers the program text, the schemas of [tools] and the values of [inputs], and its
 * journal's header names this tool. A durable run that cannot
 * continue safely fails the agent run instead of returning an output; see
 * [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode].
 *
 * @param tools the tools a program may call. They must have distinct names, and none may be a code-mode tool.
 * @param limits what bounds each program.
 * @param name the tool's name, as the LLM sees it. Only an agent with several code-mode tools needs to change it:
 *   Koog's tool registry holds one tool per name, so each code-mode tool needs a name of its own, such as
 *   `run_transfer_code` and `run_analysis_code` for programs that may send money and programs that may only read.
 * @param inputs the values programs read as `inputs.<name>`; they must have distinct names. None by default.
 */
public class CodeModeTool(
    tools: List<ToolBase<*, *>>,
    private val limits: CodeModeLimits = CodeModeLimits(),
    name: String = DEFAULT_NAME,
    inputs: List<ProgramInput> = emptyList(),
) : ToolBase<CodeModeTool.Args, ProgramResult>(
        typeToken<Args>(),
        typeToken<ProgramResult>(),
        name,
        describe(tools, inputs),
    ) {
    /**
     * A code-mode tool whose programs call every tool in [registry] but code-mode tools, so that one registry lists the
     * tools for both the agent and its programs.
     */
    public constructor(
        registry: ToolRegistry,
        limits: CodeModeLimits = CodeModeLimits(),
        name: String = DEFAULT_NAME,
        inputs: List<ProgramInput> = emptyList(),
    ) : this(registry.tools.filterNot { it is CodeModeTool }, limits, name, inputs)

    /** The tool's argument. */
    @Serializable
    public data class Args(
        @property:LLMDescription("The JavaScript program to run.")
        val code: String,
    )

    private val leafTools = tools.toList()
    private val tools = leafTools.map { it.descriptor }
    private val toolsByName = this.tools.associateBy { it.name }
    private val toolNames = this.tools.map { it.name }
    private val inputs = inputs.toList()

    init {
        require(leafTools.none { it is CodeModeTool }) {
            "A code-mode tool's programs can't call another code-mode tool: ${leafTools.filter { it is CodeModeTool }}"
        }
        val duplicates =
            toolNames
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        require(duplicates.isEmpty()) { "A code-mode tool's tools must have distinct names; repeated: $duplicates" }
        require(name !in toolNames) { "Code-mode tool $name has a tool of the same name" }
        val repeatedInputs =
            this.inputs
                .groupingBy { it.name }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        require(repeatedInputs.isEmpty()) {
            "A code-mode tool's inputs must have distinct names; repeated: $repeatedInputs"
        }
    }

    /**
     * This tool and the tools its programs call: an agent's tool registry, or part of one. Several code-mode tools'
     * registries add up with `+`, which keeps one tool of each name.
     */
    public val toolRegistry: ToolRegistry by lazy { ToolRegistry { tools(leafTools + this@CodeModeTool) } }

    /**
     * Runs [args]' program and returns its [ProgramResult.Success]. If the program failed, throws
     * [ProgramFailureException] with its [ProgramResult.Failure] instead, so that Koog reports the call as failed.
     *
     * Takes the agent's context from [metadata], where Koog's environment puts it: the program's calls go through its
     * environment, and with [DurableCodeMode][dev.alessandrojcm.codemode.durable.DurableCodeMode] installed the run is
     * durable. The [inputs]' values are computed first, in that context. An environment that drops the metadata, such
     * as Koog's testing feature's, leaves it empty; [CodeModeTracing] or `DurableCodeMode`, installed after that
     * feature, hands it over another way.
     */
    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): ProgramResult {
        val callMetadata =
            metadata.takeIf { it.agentContext != null }
                ?: currentCoroutineContext()[ForwardedMetadata]?.metadata
                ?: metadata
        val context =
            checkNotNull(callMetadata.agentContext) {
                "Code-mode tool $name runs only in an agent run, whose environment gives it the agent's context. An " +
                    "environment that drops tool calls' metadata, such as Koog's testing feature's, doesn't: install " +
                    "CodeModeTracing after that feature"
            }
        val call = CodeModeCall.of(callMetadata)
        val environment = call?.programEnvironment(context) ?: context.environment
        val callId = call?.toolCallId
        val durable = context.feature(DurableCodeMode)
        return if (durable == null) {
            val inputValues = inputs.valuesIn(context)
            run(args.code, environment, inputValues, callId?.let { DurableRuns.runId(context.runId, it) }, callId)
        } else {
            durable.runDurably(context, callId, name) {
                run(args.code, environment, inputs.valuesIn(context), codeModeCallId = callId)
            }
        }
    }

    /**
     * Runs [code] with its calls going through [environment] and the [inputs]' values [inputValues], durably if a
     * [DurableProgramRun] is in the coroutine context, and as run [runId] otherwise (a random one if `null`). Returns
     * the program's [ProgramResult.Success], or throws [ProgramFailureException]. [codeModeCallId], the tool-call id
     * of the code-mode call running it, goes into its calls' [ProgramCall].
     */
    internal suspend fun run(
        code: String,
        environment: AIAgentEnvironment,
        inputValues: JsonObject? = null,
        runId: String? = null,
        codeModeCallId: String? = null,
    ): ProgramResult {
        val durable = currentCoroutineContext()[DurableProgramRun]
        val program = Program(code.wellFormed(), inputValues, codeModeCallId)
        val result =
            if (durable == null) {
                runProgram(program, environment, journal = null, keys = RunKeys(runId ?: randomRunId()))
            } else {
                runDurably(program, environment, durable)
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
     * [ProgramRunReporter] in the coroutine context, if any. A program that failed is a result here, not a failure.
     */
    private suspend fun runDurably(
        program: Program,
        environment: AIAgentEnvironment,
        durable: DurableProgramRun,
    ): ProgramResult {
        val tally = ProgramRunTally(durable.runId)
        val outcome = outcomeOf { runDurably(program, environment, durable, tally) }
        val failure = outcome.exceptionOrNull()
        if (failure !is CancellationException) {
            val report = tally.report(failure)
            if (report.recovered) logger.info { report.describe() }
            currentCoroutineContext()[ProgramRunReporter]?.ended(report)
        }
        return outcome.getOrThrow()
    }

    private suspend fun runDurably(
        program: Program,
        environment: AIAgentEnvironment,
        durable: DurableProgramRun,
        tally: ProgramRunTally,
    ): ProgramResult =
        when (val claimed = JournaledRun.claim(durable, program.code, tools, program.inputs, name)) {
            is JournaledRun.Claimed.Finished -> {
                tally.finishedEpoch = claimed.epoch
                claimed.result
            }

            is JournaledRun.Claimed.Running -> {
                tally.run = claimed.run
                runProgram(program, environment, claimed.run, RunKeys(claimed.run.runId, claimed.run.generation))
                    .also { claimed.run.complete(it) }
            }
        }

    /**
     * Runs [program], its calls going through [environment] under [keys], and through [journal] if the run is durable.
     * A failure to journal ends the run at once and is thrown here, rather than reaching the program.
     *
     * A failure lists the calls that completed: the journal's records for a durable run, so that a replay, which may
     * resume from a snapshot without making the calls behind it again, lists the same calls as the first execution.
     */
    private suspend fun runProgram(
        program: Program,
        environment: AIAgentEnvironment,
        journal: JournaledRun?,
        keys: RunKeys,
    ): ProgramResult =
        // A runtime per run: it is cheap to make, and its host is bound to this run's scope.
        supervisorScope {
            val fatal = CompletableDeferred<Throwable>()
            val running = limits.maxConcurrentToolCalls?.let { Semaphore(it) }
            val completed = ConcurrentLinkedQueue<ProgramResult.Call>()
            val host =
                ScopedToolHost(this, fatal.takeIf { journal != null }) { callKey, name, argsJson ->
                    // Only calls that run take a permit: a durable run's replayed calls don't run their tool.
                    val tool = toolsByName.getValue(name)
                    val origin = keys.programCall(this@CodeModeTool.name, program.codeModeCallId, callKey)
                    val live =
                        suspend {
                            if (running == null) {
                                environment.callTool(origin, tool, argsJson)
                            } else {
                                running.withPermit { environment.callTool(origin, tool, argsJson) }
                            }
                        }
                    if (journal == null) {
                        val result = live()
                        completed += completedCall(name, argsJson, result)
                        ToolReply(seq = null, result.toOutcome())
                    } else {
                        // After a failure no call may run: its effect could not be journaled.
                        if (fatal.isCompleted) throw fatal.await()
                        journal.call(callKey, name, argsJson, if (isJsonObject(argsJson)) live else refused(name))
                    }
                }
            CodeModeRuntime(toolNames, host, limits.runtimeLimits(), journal?.determinism).use { runtime ->
                val abortOnFailure =
                    launch {
                        val _ = fatal.await()
                        runtime.abort()
                    }
                val bindings = program.bindingsJson()
                val outcome =
                    journal?.execute(runtime, program.code, bindings)
                        ?: runtime.abortingOnCancel { execute(program.code, keys.prefix, bindings) }
                abortOnFailure.cancel()
                coroutineContext.cancelChildren()
                if (fatal.isCompleted) throw fatal.await()
                val calls = if (outcome.error == null) emptyList() else journal?.completedCalls() ?: completed.toList()
                outcome.toResult(limits, calls, toolNames)
            }
        }

    public companion object {
        /** A code-mode tool's name unless it is given another, as the LLM sees it. */
        public const val DEFAULT_NAME: String = "run_code"

        /** The key under which a tool a program calls finds its call key in its [ToolCallMetadata]. */
        internal const val CALL_KEY: String = "koog.codemode.callKey"

        /** The key under which a tool a program calls finds where the call came from, a [ProgramCall]. */
        internal const val PROGRAM_CALL: String = "koog.codemode.programCall"

        /**
         * The call key of the call [metadata] belongs to, or `null` if the call didn't come from a code-mode program.
         * Koog's [MessagePart.Tool.Call] for the call has it as its id too.
         *
         * The call key is `<runId>:<generation>:<callIndex>`: the run id, a generation, and the call's place in program
         * order. In a durable program run the generation is its journal's
         * ([JournalHeader.generation][dev.alessandrojcm.codemode.durable.JournalHeader.generation]); otherwise each
         * execution draws one. Recovery runs the call that was in flight when the run died again, with the same call
         * key, so a tool with side effects dedupes on it, with a
         * [IdempotencyStore][dev.alessandrojcm.codemode.durable.IdempotencyStore] for example. Four rules apply:
         * - **Return the original result.** A call key seen before must get the result the first call returned, not
         *   just skip the effect: otherwise the recovered program may take another path, or diverge from its journal.
         * - **Only a [ai.koog.agents.core.tools.ToolBase] sees the key.** Koog passes the call's metadata to
         *   `ToolBase.execute(args, metadata)`; `@Tool` methods of a `ToolSet` and `Tool` subclasses don't receive it,
         *   so they can't dedupe.
         * - **A crash between the effect and its record repeats the effect.** They are two steps unless the tool's
         *   storage writes both in one transaction.
         * - **The key is stable only in durable code mode.** It takes `DurableCodeMode` installed with a shared
         *   journal store, Koog's `Persistence` restoring the LLM response that made the `run_code` call, and the same
         *   session id. Without `DurableCodeMode` each execution draws a new generation, so no key ever repeats. A run
         *   deleted with [DurableRuns.delete][dev.alessandrojcm.codemode.durable.DurableRuns.delete] and run again
         *   gets a new generation, so its calls run again rather than matching the deleted run's.
         */
        public fun callKeyOf(metadata: ToolCallMetadata): String? = metadata[CALL_KEY] as? String

        /**
         * Where the call [metadata] belongs to came from: the code-mode tool and call that ran its program, the run id,
         * its call key and call index. `null` if the call didn't come from a code-mode program.
         */
        public fun programCallOf(metadata: ToolCallMetadata): ProgramCall? = metadata[PROGRAM_CALL] as? ProgramCall
    }
}

private val logger = KotlinLogging.logger {}

private fun ProgramRunReport.describe(): String {
    val claimed = epoch?.let { "at epoch $it" }.orEmpty()
    val failed = failure?.let { ", then failed: $it" }.orEmpty()
    return if (returnedRecordedOutput) {
        "Program run $runId had finished; returned its recorded output $claimed"
    } else {
        val snapshot = resumedFromSnapshot?.let { " from a snapshot after $it results," }.orEmpty()
        "Program run $runId resumed $claimed:$snapshot replayed $replayedCalls calls from its journal, " +
            "ran $liveCalls live$failed"
    }
}

/**
 * Runs a program's call as the agent runs the LLM's: decoded, executed, encoded and reported to Koog's features by the
 * environment. The call's id is its [origin]'s call key, which the tool also finds in its metadata under
 * [CodeModeTool.CALL_KEY], with [origin] under [CodeModeTool.PROGRAM_CALL].
 * The program receives the tool's result JSON, or a failure with what the LLM would read. When the tool could not take
 * the arguments (see [isArgumentFailure]), the failure says how they don't match [tool]'s signature instead, since
 * Koog's message would describe the Kotlin code that decodes them.
 *
 * The call reaches the environment even when its arguments don't match, so that Koog's features see it, and a tool
 * that tolerates them, such as one that ignores an unknown argument, still runs.
 *
 * The result is made [wellFormed] here, before it is journaled, so that a replay gives the program the same text.
 */
private suspend fun AIAgentEnvironment.callTool(
    origin: ProgramCall,
    tool: ToolDescriptor,
    argsJson: String,
): RecordedResult {
    val call = MessagePart.Tool.Call(id = origin.callKey, tool = tool.name, args = argsJson)
    val metadata = ToolCallMetadata.of(CodeModeTool.CALL_KEY to origin.callKey, CodeModeTool.PROGRAM_CALL to origin)
    val result = executeTool(call, metadata)
    val kind = result.resultKind
    if (kind !is ToolResultKind.Success) {
        val failure = (kind as? ToolResultKind.Failure)?.error
        val readable = if (failure != null && isArgumentFailure(failure)) tool.argumentError(argsJson) else null
        return RecordedResult.Threw((readable ?: result.output).wellFormed())
    }
    return RecordedResult.Returned(
        result.result
            ?.toKotlinxJsonElement()
            ?.toString()
            ?.wellFormed() ?: "null",
    )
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
 * waits. In a supervisor scope a failed call fails only its own `await`, which UniFFI hands to the program.
 *
 * If [failures] is not null, a call that fails other than by cancellation completes it instead, which must end the run,
 * and is left unanswered until [scope]'s children are cancelled. The program must not see such a failure: a snapshot
 * taken before the run has ended would hold it, and every recovery from that snapshot would fail with it.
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
        val running =
            scope.async {
                if (failures == null) return@async invoke(callKey, name, argsJson)
                val outcome = outcomeOf { invoke(callKey, name, argsJson) }
                val failure = outcome.exceptionOrNull()
                if (failure != null && failure !is CancellationException) {
                    val _ = failures.complete(failure)
                    awaitCancellation()
                }
                outcome.getOrThrow()
            }
        return running.await()
    }
}

/**
 * The program's [ProgramResult]. An error from one of [limits] names the limit and its value, and lists the [calls]
 * that completed. An error from calling a tool that isn't one of [toolNames] lists them.
 */
private fun ProgramOutcome.toResult(
    limits: CodeModeLimits,
    calls: List<ProgramResult.Call>,
    toolNames: List<String>,
): ProgramResult {
    val failure = error
    return if (failure == null) {
        ProgramResult.Success(Json.parseToJsonElement(valueJson ?: "null"), logs)
    } else {
        val kind = ProgramFailureKind(failure.kind)
        ProgramResult.Failure(kind, failure.message.listingTools(toolNames), limits.describe(kind), logs, calls)
    }
}

/**
 * A program to run: its [code], the [inputs]' values it reads as `inputs`, if any, and the tool-call id of the
 * code-mode call that runs it, if known.
 */
private class Program(
    val code: String,
    val inputs: JsonObject?,
    val codeModeCallId: String?,
) {
    /** The program's globals besides `tools`, as psychoscript binds them: `inputs`, if it has any. */
    fun bindingsJson(): String? = inputs?.let { JsonObject(mapOf(INPUTS_GLOBAL to it)).toString().wellFormed() }
}

/** Whether [argsJson], compact JSON the native library wrote, is an object: the only arguments a tool can take. */
private fun isJsonObject(argsJson: String): Boolean = argsJson.startsWith('{')

/**
 * What a durable run journals for a call of [tool] with anything but an object, instead of running the tool. The native
 * library throws the program a `TypeError` with this message; the record gives that error its place in delivery order.
 */
private fun refused(tool: String): suspend () -> RecordedResult =
    { RecordedResult.Threw("tools.$tool takes one object of named arguments") }

/** The global a program reads its inputs from. */
private const val INPUTS_GLOBAL = "inputs"

/**
 * The run id [runId] of a program run and the [generation] of its call keys, which start with [prefix],
 * `<runId>:<generation>`. Outside durable mode a generation is drawn for each execution, so that no call key repeats
 * even if a run id does.
 */
private class RunKeys(
    val runId: String,
    val generation: String = randomGeneration(),
) {
    val prefix: String = "$runId:$generation"

    /** Where the call [callKey], made by a program of code-mode tool [codeModeTool], comes from. */
    fun programCall(
        codeModeTool: String,
        codeModeCallId: String?,
        callKey: String,
    ): ProgramCall {
        val callId =
            checkNotNull(callKey.removePrefix("$prefix:").takeIf { it != callKey }?.toLongOrNull()) {
                "Call key $callKey does not belong to program run $runId"
            }
        return ProgramCall(codeModeTool, codeModeCallId, runId, callKey, callId)
    }
}

/** How many random bytes a random run id has: 32 hex digits, as many as the native library's own. */
private const val RANDOM_RUN_ID_BYTES = 16

/** A run id for a program run whose code-mode call's id is unknown: 32 random hex digits. */
private fun randomRunId(): String = Random.nextBytes(RANDOM_RUN_ID_BYTES).toHexString()

/** psychoscript's message for `tools.<name>(…)` when `tools` has no such function. */
private val NOT_A_FUNCTION = Regex("""tools\.([A-Za-z_$][\w$]*) is not a function\.""")

/**
 * This message, with the tools' names added if it says that a `tools.<name>` that isn't one of [toolNames] is not a
 * function: `TypeError: tools.compare is not a function. The tools are lessThan, greaterThan.`
 */
private fun String.listingTools(toolNames: List<String>): String {
    val match = NOT_A_FUNCTION.find(this)?.takeIf { it.groupValues[1] !in toolNames } ?: return this
    val tools = if (toolNames.isEmpty()) "There are no tools." else "The tools are ${toolNames.joinToString()}."
    return replaceRange(match.range, "${match.value} $tools")
}
