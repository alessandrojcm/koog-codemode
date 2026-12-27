package dev.alessandrojcm.codemode

import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.environment.GenericAgentEnvironment
import ai.koog.agents.core.environment.ReceivedToolResult
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.message.MessagePart
import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.DurableRuns
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramMismatchException
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import dev.alessandrojcm.codemode.durable.ReplayDivergedException
import dev.alessandrojcm.codemode.durable.programHash
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * One tool, `step`, that returns the name it is given, after waiting for that name's gate when one is set. It records
 * the names it was called with and the call keys it found in its metadata.
 */
private class Steps(
    vararg gated: String,
) : ToolBase<Steps.Args, String>(typeToken<Args>(), typeToken<String>(), "step", "Returns its name.") {
    @Serializable
    data class Args(
        val name: String,
    )

    val gates = ConcurrentHashMap(gated.associateWith { CompletableDeferred<Unit>() })
    val started = MutableStateFlow(emptyList<String>())
    val calls: List<String> get() = started.value
    val keys = ConcurrentLinkedQueue<String>()

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        started.update { it + args.name }
        keys += CodeModeTool.callKeyOf(metadata).orEmpty()
        gates[args.name]?.await()
        return args.name
    }
}

/** Koog's own environment over [steps], recording the id of each call it runs. */
private class StepsEnvironment(
    steps: Steps,
) : AIAgentEnvironment {
    private val environment =
        GenericAgentEnvironment(
            agentId = "test",
            logger = KotlinLogging.logger {},
            toolRegistry = ToolRegistry { tool(steps) },
            serializer = KotlinxSerializer(),
        )
    val callIds = ConcurrentLinkedQueue<String>()

    override suspend fun executeTool(toolCall: MessagePart.Tool.Call): ReceivedToolResult =
        executeTool(toolCall, ToolCallMetadata.EMPTY)

    override suspend fun executeTool(
        toolCall: MessagePart.Tool.Call,
        metadata: ToolCallMetadata,
    ): ReceivedToolResult {
        callIds += toolCall.id
        return environment.executeTool(toolCall, metadata)
    }

    override suspend fun reportProblem(exception: Throwable) = environment.reportProblem(exception)
}

private class SimulatedCrash : RuntimeException("simulated crash")

/**
 * An in-memory store that counts appends and can crash where a run would record its output, as a node dying after the
 * program ended but before its output was journaled.
 */
private class ObservedStore(
    private val store: JournalStore = InMemoryJournalStore(),
) : JournalStore by store {
    val appends = MutableStateFlow(0)
    var crashOnFinish = false
    var unrecordedOutput: String? = null

    override suspend fun recordCall(
        runId: String,
        epoch: Long,
        call: RecordedCall,
    ) {
        store.recordCall(runId, epoch, call)
        appends.update { it + 1 }
    }

    override suspend fun complete(
        runId: String,
        epoch: Long,
        programResultJson: String,
    ) {
        if (crashOnFinish) {
            unrecordedOutput = programResultJson
            throw SimulatedCrash()
        }
        store.complete(runId, epoch, programResultJson)
    }

    suspend fun records(runId: String = RUN_ID): List<RecordedCall> = checkNotNull(read(runId)).calls
}

private const val RUN_ID = "run-1"

/** Runs [program] as an agent would, durably under [runId] in [store]. */
private suspend fun runDurably(
    program: String,
    steps: Steps,
    store: JournalStore,
    runId: String = RUN_ID,
    environment: AIAgentEnvironment = StepsEnvironment(steps),
): String = runDurably(program, CodeModeTool(listOf(steps)), environment, DurableProgramRun(store, runId))

/**
 * Runs [program] as an agent would, in [codeMode] as [durable], its calls going to [environment].
 */
private suspend fun runDurably(
    program: String,
    codeMode: CodeModeTool,
    environment: AIAgentEnvironment,
    durable: DurableProgramRun,
): String =
    withContext(durable) {
        codeMode.runForResult(program.trimIndent(), environment).render()
    }

/** What the LLM reads for a run's recorded [output]: the [ProgramResult] it holds as JSON, rendered. */
private fun rendered(output: String): String =
    programResultJson.decodeFromString(ProgramResult.serializer(), output).render()

class DurableCodeModeTest {
    /** Three calls in parallel, then one depending on all of them. */
    private val parallelProgram =
        """
        const [a, b, c] = await Promise.all([
          tools.step({ name: "a" }), tools.step({ name: "b" }), tools.step({ name: "c" }),
        ])
        const d = await tools.step({ name: a + b + c })
        return [a, b, c, d]
        """

    @Test
    fun `a run that died during Promise all resumes without repeating the calls it journaled`() =
        runTest(timeout = 20.seconds) {
            val store = ObservedStore()
            // c never finishes the first time: the run dies with a and b journaled and c in flight.
            val first = Steps("c")
            val crashed = launch { val _ = runDurably(parallelProgram, first, store) }
            val _ = store.appends.first { it == 2 }
            val _ = first.started.first { "c" in it }
            crashed.cancel()
            crashed.join()
            assertEquals(listOf("a", "b"), store.records().map { it.result.json() }.sorted())

            // A fresh runtime and fresh tools resume the run from the journal.
            val second = Steps()
            val resumed = runDurably(parallelProgram, second, store)

            val uninterrupted = runDurably(parallelProgram, Steps(), InMemoryJournalStore())
            assertEquals(uninterrupted, resumed)
            assertEquals("""["a","b","c","abc"]""", resumed)
            assertEquals(listOf("a", "b", "c"), first.calls.sorted())
            assertEquals(listOf("c", "abc"), second.calls, "only c, in flight at the crash, and d run again")
            val journal = checkNotNull(store.read(RUN_ID))
            assertEquals(2, journal.epoch)
            assertEquals(resumed, rendered(checkNotNull(journal.programResultJson)))
            assertEquals(listOf(0L, 1L, 2L, 3L), journal.calls.map { it.deliveryIndex })
            assertEquals(listOf(0L, 1L, 2L, 3L), journal.calls.map { it.callIndex }.sorted())
        }

    @Test
    fun `a resumed run counts its replayed calls toward maxToolCalls, under limits outside the program hash`() =
        runTest(timeout = 20.seconds) {
            val program =
                """
                const out = []
                for (const name of ["a", "b", "c", "d"]) {
                  try { out.push(await tools.step({ name })) } catch (error) { out.push(error.message) }
                }
                return out
                """
            val store = ObservedStore()

            suspend fun run(
                steps: Steps,
                limits: CodeModeLimits,
            ): String {
                val codeMode = CodeModeTool(listOf(steps), limits)
                return runDurably(program, codeMode, StepsEnvironment(steps), DurableProgramRun(store, RUN_ID))
            }
            // c never finishes the first time: the run dies with a and b journaled and c in flight.
            val first = Steps("c")
            val crashed = launch { val _ = run(first, CodeModeLimits(maxToolCalls = 3)) }
            val _ = store.appends.first { it == 2 }
            val _ = first.started.first { "c" in it }
            crashed.cancel()
            crashed.join()

            // Other limits than the first execution's: they are no part of the program hash, so the run resumes.
            val second = Steps()
            val limits =
                CodeModeLimits(timeout = null, maxToolCalls = 3, maxConcurrentToolCalls = 1, maxSteps = 100_000)
            val resumed = run(second, limits)

            val refused = "The program made more than 3 tool calls; tools.step was not called."
            assertEquals("""["a","b","c","$refused"]""", resumed)
            assertEquals(listOf("c"), second.calls, "a and b replay and count; d, the fourth call, is refused")
            assertEquals(
                listOf("a", "b", "c"),
                store.records().map { it.result.json() },
                "a refused call is not journaled",
            )
        }

    @Test
    fun `tools get the call key in their metadata and as the call's id`() =
        runTest {
            val steps = Steps()
            val environment = StepsEnvironment(steps)

            val store = InMemoryJournalStore()
            val _ = runDurably(parallelProgram, steps, store, "keyed", environment)

            val generation = checkNotNull(store.read("keyed")).header.generation
            val expected = (0..3).map { "keyed:$generation:$it" }
            assertEquals(expected, steps.keys.sorted())
            assertEquals(expected, environment.callIds.sorted())
        }

    @Test
    fun `a run deleted and run again makes its calls under call keys of a new generation`() =
        runTest {
            val steps = Steps()
            val store = InMemoryJournalStore()
            val _ = runDurably(parallelProgram, steps, store, "again")
            val first = checkNotNull(store.read("again")).header.generation

            assertTrue(DurableRuns(store).delete("again"))
            val _ = runDurably(parallelProgram, steps, store, "again")

            val second = checkNotNull(store.read("again")).header.generation
            assertNotEquals(first, second)
            assertEquals(
                ((0..3).map { "again:$first:$it" } + (0..3).map { "again:$second:$it" }).sorted(),
                steps.keys.sorted(),
                "a tool deduping on the call key runs the new run's calls",
            )
        }

    /** Starts the slow call first, so a replay answering in call order would make it win. */
    private val raceProgram =
        """
        const slow = tools.step({ name: "slow" })
        const fast = tools.step({ name: "fast" })
        const winner = await Promise.race([slow, fast])
        await Promise.all([slow, fast])
        return winner
        """

    @Test
    fun `a replay of Promise race picks the original winner, though replayed calls answer in call order`() =
        runTest(timeout = 20.seconds) {
            val store = ObservedStore()
            val first = Steps("slow")
            // slow finishes only once fast has been journaled, so fast wins the first time.
            val _ =
                launch {
                    val _ = store.appends.first { it == 1 }
                    val _ = first.gates.getValue("slow").complete(Unit)
                }
            store.crashOnFinish = true
            val _ = assertFailsWith<SimulatedCrash> { runDurably(raceProgram, first, store) }
            assertEquals("""{"type":"success","value":"fast"}""", store.unrecordedOutput)
            assertEquals(listOf("fast", "slow"), store.records().map { it.result.json() })

            // Both calls are journaled: the replay answers slow (call 0) before fast (call 1).
            store.crashOnFinish = false
            val second = Steps()
            val replayed = runDurably(raceProgram, second, store)

            assertEquals("\"fast\"", replayed)
            assertEquals(emptyList(), second.calls)
        }

    @Test
    fun `a resumed Promise race keeps its journaled winner when the live call is now faster`() =
        runTest(timeout = 20.seconds) {
            val store = ObservedStore()
            // The run dies with fast journaled and slow still running.
            val first = Steps("slow")
            val crashed = launch { val _ = runDurably(raceProgram, first, store) }
            val _ = store.appends.first { it == 1 }
            val _ = first.started.first { "slow" in it }
            crashed.cancel()
            crashed.join()

            // This time slow answers at once, live, and was called first.
            val second = Steps()
            val resumed = runDurably(raceProgram, second, store)

            assertEquals("\"fast\"", resumed)
            assertEquals(listOf("slow"), second.calls)
        }

    @Test
    fun `Math random, crypto and Date now give the same values on replay`() =
        runTest(timeout = 20.seconds) {
            val program =
                """
                const before = [Math.random(), Date.now(), crypto.randomUUID()]
                await tools.step({ name: "x" })
                return [...before, Math.random(), Date.now()]
                """
            val store = ObservedStore()
            store.crashOnFinish = true
            val _ = assertFailsWith<SimulatedCrash> { runDurably(program, Steps(), store) }
            store.crashOnFinish = false

            val replayed = runDurably(program, Steps(), store)

            assertEquals(rendered(checkNotNull(store.unrecordedOutput)), replayed)
            val values = Json.parseToJsonElement(replayed).jsonArray
            val startedAt = checkNotNull(store.read(RUN_ID)).header.startedAt.toEpochMilliseconds()
            assertEquals(startedAt, values[1].jsonPrimitive.long)
            assertEquals(startedAt, values[4].jsonPrimitive.long, "Date.now does not advance within a run")
            assertNotEquals(values[0], values[3])
            val otherRun = runDurably(program, Steps(), InMemoryJournalStore(), "another-run")
            assertNotEquals(replayed, otherRun, "each run gets a seed of its own")
        }

    @Test
    fun `a finished run returns its output without running again`() =
        runTest {
            val store = InMemoryJournalStore()
            val first = runDurably(parallelProgram, Steps(), store)

            val steps = Steps()
            val again = runDurably(parallelProgram, steps, store)

            assertEquals(first, again)
            assertEquals(emptyList(), steps.calls)
        }

    @Test
    fun `a run whose owner was fenced out fails instead of delivering`() =
        runTest(timeout = 20.seconds) {
            val store = ObservedStore()
            val steps = Steps("a")
            val stale =
                launch {
                    val _ =
                        assertFailsWith<FencedOutException> {
                            runDurably("""return await tools.step({ name: "a" })""", steps, store)
                        }
                }
            // Another owner takes the run over while a is running.
            val _ = steps.started.first { "a" in it }
            val takeover = store.claim(checkNotNull(store.read(RUN_ID)).header, epoch = null)
            val _ = steps.gates.getValue("a").complete(Unit)
            stale.join()

            assertEquals(2, takeover.epoch)
            assertEquals(emptyList(), store.records())
            assertNull(store.read(RUN_ID)?.programResultJson)
        }

    @Test
    fun `another program under a journaled run id is rejected without taking the run over`() =
        runTest {
            val store = InMemoryJournalStore()
            val _ = runDurably("""return tools.step({ name: "a" })""", Steps(), store)

            val _ =
                assertFailsWith<ProgramMismatchException> {
                    runDurably("""return tools.step({ name: "b" })""", Steps(), store)
                }

            assertEquals(1, store.read(RUN_ID)?.epoch)
        }

    @Test
    fun `a replay with the program's inputs goes on, and other inputs are rejected`() =
        runTest {
            val program =
                """return [await tools.step({ name: inputs.first }), await tools.step({ name: inputs.second })]"""
            val inputs =
                buildJsonObject {
                    put("first", "a")
                    put("second", "b")
                }
            val store = InMemoryJournalStore()
            val tools = listOf(Steps().descriptor)
            // An earlier execution journaled the first call, then died.
            val header =
                JournalHeader(
                    RUN_ID,
                    programHash(program, tools, inputs),
                    1,
                    Instant.fromEpochMilliseconds(0),
                    codeModeToolName = "run_code",
                )
            val epoch = store.claim(header, epoch = null).epoch
            store
                .recordCall(
                    RUN_ID,
                    epoch,
                    RecordedCall(0, 0, "step", """{"name":"a"}""", RecordedResult.Returned("\"a\"")),
                )
            val steps = Steps()
            val codeMode = CodeModeTool(listOf(steps))

            val _ =
                assertFailsWith<ProgramMismatchException> {
                    withContext(DurableProgramRun(store, RUN_ID)) {
                        codeMode.run(program, StepsEnvironment(steps), buildJsonObject { put("first", "a") })
                    }
                }
            val replayed =
                withContext(DurableProgramRun(store, RUN_ID)) { codeMode.run(program, StepsEnvironment(steps), inputs) }

            assertEquals("""["a","b"]""", replayed.render())
            assertEquals(listOf("b"), steps.calls, "a was replayed from the journal")
            assertEquals("run_code", store.read(RUN_ID)?.header?.codeModeToolName)
        }

    @Test
    fun `a durable run's journal header names the code-mode tool that ran it`() =
        runTest {
            val store = InMemoryJournalStore()
            val steps = Steps()

            val _ =
                runDurably(
                    """return tools.step({ name: "a" })""",
                    CodeModeTool(listOf(steps), name = "run_steps"),
                    StepsEnvironment(steps),
                    DurableProgramRun(store, RUN_ID),
                )

            assertEquals("run_steps", store.read(RUN_ID)?.header?.codeModeToolName)
        }

    @Test
    fun `a replay that calls something other than the journal recorded fails`() =
        runTest {
            val program = """return tools.step({ name: "a" })"""
            val store = InMemoryJournalStore()
            val header =
                JournalHeader(
                    RUN_ID,
                    programHash(program, listOf(Steps().descriptor)),
                    1,
                    Instant.fromEpochMilliseconds(0),
                )
            val epoch = store.claim(header, epoch = null).epoch
            store
                .recordCall(
                    RUN_ID,
                    epoch,
                    RecordedCall(0, 0, "step", """{"name":"b"}""", RecordedResult.Returned("\"b\"")),
                )

            val _ = assertFailsWith<ReplayDivergedException> { runDurably(program, Steps(), store) }
        }

    @Test
    fun `a call whose argument isn't an object is journaled as failed without running its tool`() =
        runTest(timeout = 20.seconds) {
            val program =
                """
                let caught
                try { await tools.step("a") } catch (e) { caught = e.name + ": " + e.message }
                return [caught, await tools.step({ name: "b" })]
                """
            val message = "tools.step takes one object of named arguments"
            val store = ObservedStore().apply { crashOnFinish = true }
            val first = Steps()
            val _ = assertFailsWith<SimulatedCrash> { runDurably(program, first, store) }
            assertEquals(listOf("b"), first.calls)
            assertEquals(RecordedResult.Threw(message), store.records().first().result)

            store.crashOnFinish = false
            val second = Steps()
            val replayed = runDurably(program, second, store)

            assertEquals("""["TypeError: $message","b"]""", replayed)
            assertEquals(emptyList(), second.calls)
        }

    @Test
    fun `holding results for delivery order does not stall parallel calls`() =
        runTest(timeout = 20.seconds) {
            val program =
                """
                return Promise.all([tools.step({ name: "a" }), tools.step({ name: "b" }), tools.step({ name: "c" })])
                """
            val store = ObservedStore()
            val steps = Steps("a", "b")
            val run = launch { assertEquals("""["a","b","c"]""", runDurably(program, steps, store)) }

            // c, called last, is journaled while a and b still run; then b, then a.
            val _ = store.appends.first { it == 1 }
            val _ = steps.gates.getValue("b").complete(Unit)
            val _ = store.appends.first { it == 2 }
            val _ = steps.gates.getValue("a").complete(Unit)
            run.join()

            assertEquals(listOf("c", "b", "a"), store.records().map { it.result.json() })
        }
}

private fun RecordedResult.json(): String =
    when (this) {
        is RecordedResult.Returned -> Json.parseToJsonElement(json).jsonPrimitive.content
        is RecordedResult.Threw -> message
    }
