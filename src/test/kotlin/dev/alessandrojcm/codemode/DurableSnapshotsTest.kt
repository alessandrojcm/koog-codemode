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
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.InMemorySnapshotStore
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import dev.alessandrojcm.codemode.durable.ReplayDivergedException
import dev.alessandrojcm.codemode.durable.SNAPSHOT_BUILD
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.durable.programHash
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.locks.LockSupport
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** One tool, `step`, returning the name it is given once that name's gate, if any, is open; it records each call. */
private class GatedSteps(
    vararg gated: String,
) : ToolBase<GatedSteps.Args, String>(typeToken<Args>(), typeToken<String>(), "step", "Returns its name.") {
    @Serializable
    data class Args(
        val name: String,
    )

    val gates = ConcurrentHashMap(gated.associateWith { CompletableDeferred<Unit>() })
    val started = MutableStateFlow(emptyList<String>())
    val calls: List<String> get() = started.value

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): String {
        started.update { it + args.name }
        gates[args.name]?.await()
        return args.name
    }

    fun open(name: String) {
        val _ = gates.getValue(name).complete(Unit)
    }
}

private class GatedEnvironment(
    steps: GatedSteps,
) : AIAgentEnvironment {
    private val environment =
        GenericAgentEnvironment(
            agentId = "test",
            logger = KotlinLogging.logger {},
            toolRegistry = ToolRegistry { tool(steps) },
            serializer = KotlinxSerializer(),
        )

    override suspend fun executeTool(toolCall: MessagePart.Tool.Call): ReceivedToolResult =
        executeTool(toolCall, ToolCallMetadata.EMPTY)

    override suspend fun executeTool(
        toolCall: MessagePart.Tool.Call,
        metadata: ToolCallMetadata,
    ): ReceivedToolResult = environment.executeTool(toolCall, metadata)

    override suspend fun reportProblem(exception: Throwable) = environment.reportProblem(exception)
}

/** An in-memory journal that counts appends. */
private class CountingJournal(
    private val store: JournalStore = InMemoryJournalStore(),
) : JournalStore by store {
    val appends = MutableStateFlow(0)

    override suspend fun recordCall(
        runId: String,
        epoch: Long,
        call: RecordedCall,
    ) {
        store.recordCall(runId, epoch, call)
        appends.update { it + 1 }
    }
}

private class StoreDown : RuntimeException("the snapshot store is down")

/** An in-memory snapshot store that records what it is asked, and can fail every call of a kind. */
private class WatchedSnapshots(
    private val store: SnapshotStore = InMemorySnapshotStore(),
    private val failPuts: Boolean = false,
    private val failLatest: Boolean = false,
    private val failDeletes: Boolean = false,
) : SnapshotStore {
    /** The `delivered` of each snapshot put, in order. */
    val puts = MutableStateFlow(emptyList<Long>())
    val deletes = MutableStateFlow(0)

    override suspend fun put(snapshot: ProgramSnapshot) {
        puts.update { it + snapshot.delivered }
        if (failPuts) throw StoreDown()
        store.put(snapshot)
    }

    override suspend fun latest(
        runId: String,
        build: String,
    ): ProgramSnapshot? = if (failLatest) throw StoreDown() else store.latest(runId, build)

    override suspend fun delete(runId: String) {
        deletes.update { it + 1 }
        if (failDeletes) throw StoreDown()
        store.delete(runId)
    }
}

/** Ends the program run, as a node dying would: Koog's environment turns only an `Exception` into a tool failure. */
private class ProcessDeath : Error("simulated node crash")

/** Runs coroutines on a few threads, each after a short random pause, so that races between them go every way. */
private class JitteryDispatcher :
    CoroutineDispatcher(),
    AutoCloseable {
    private val threads = Executors.newFixedThreadPool(THREADS)

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = threads.execute {
        LockSupport.parkNanos(Random.nextLong(MAX_PAUSE_NANOS))
        block.run()
    }

    override fun close() = threads.close()

    private companion object {
        const val THREADS = 4
        const val MAX_PAUSE_NANOS = 1_000_000L
    }
}

/** How many times the crash-and-recover test runs its race, which went wrong about one time in five. */
private const val CRASHES = 100

private const val RUN_ID = "run-1"

/** Where [part] first starts in these bytes. */
private fun ByteArray.indexOf(part: ByteArray): Int =
    (0..size - part.size).first { at -> part.indices.all { this[at + it] == part[it] } }

/** These bytes with the first [from] replaced by [to], of the same length. */
private fun ByteArray.replacing(
    from: ByteArray,
    to: ByteArray,
): ByteArray {
    require(from.size == to.size)
    val at = indexOf(from)
    return copyOf().also { to.copyInto(it, at) }
}

private suspend fun runDurably(
    program: String,
    steps: GatedSteps,
    store: JournalStore,
    snapshots: SnapshotStore?,
    snapshotEvery: Int = 1,
): String {
    val durable = DurableProgramRun(store, RUN_ID, snapshots = snapshots, snapshotEvery = snapshotEvery)
    return runDurably(program, steps, durable, CodeModeLimits())
}

private suspend fun runDurably(
    program: String,
    steps: GatedSteps,
    durable: DurableProgramRun,
    limits: CodeModeLimits,
): String {
    val codeMode = CodeModeTool(listOf(steps), limits)
    return withContext(durable) {
        codeMode.runForResult(program.trimIndent(), GatedEnvironment(steps)).render()
    }
}

/** A copy of [store]'s journal of [RUN_ID] in a fresh store, its records changed by [edit]. */
private suspend fun copyJournal(
    store: JournalStore,
    edit: (RecordedCall) -> RecordedCall = { it },
): JournalStore {
    val journal = checkNotNull(store.read(RUN_ID))
    val copy = InMemoryJournalStore()
    val epoch = copy.claim(journal.header, epoch = null).epoch
    journal.calls.forEach { copy.recordCall(RUN_ID, epoch, edit(it)) }
    return copy
}

class DurableSnapshotsTest {
    /** Five calls one after another, drawing `Math.random` between them. */
    private val sequential =
        """
        const out = []
        for (const name of ["a", "b", "c", "d", "e"]) out.push(await tools.step({ name }), Math.random())
        return out
        """

    /** Runs [sequential] until it has journaled a, b and c, has a snapshot, and waits for d; then kills it. */
    private suspend fun TestScope.crashWaitingForD(
        journal: CountingJournal,
        snapshots: WatchedSnapshots,
    ): GatedSteps {
        val steps = GatedSteps("d")
        val crashed = launch { val _ = runDurably(sequential, steps, journal, snapshots, snapshotEvery = 2) }
        val _ = journal.appends.first { it == 3 }
        val _ = steps.started.first { "d" in it }
        val _ = snapshots.puts.first { puts -> puts.any { it >= 2 } }
        crashed.cancel()
        crashed.join()
        return steps
    }

    @Test
    fun `a crash after a snapshot resumes from it without replaying the results it covers`() =
        runTest(timeout = 30.seconds) {
            val journal = CountingJournal()
            val snapshots = WatchedSnapshots()
            val first = crashWaitingForD(journal, snapshots)
            assertEquals(listOf("a", "b", "c", "d"), first.calls)

            // A journal whose first record no replay of this program could match: only a run that never replays the
            // records its snapshot covers can finish over it.
            val tampered =
                copyJournal(journal) { record ->
                    if (record.deliveryIndex == 0L) record.copy(argumentsJson = """{"name":"tampered"}""") else record
                }
            val fromSnapshot = GatedSteps()
            val resumed = runDurably(sequential, fromSnapshot, tampered, snapshots)

            val replayed = runDurably(sequential, GatedSteps(), copyJournal(journal), snapshots = null)
            assertEquals(replayed, resumed, "the same values, Math.random included, as a full replay")
            assertEquals(listOf("d", "e"), fromSnapshot.calls)
            val _ =
                assertFailsWith<ReplayDivergedException> {
                    runDurably(sequential, GatedSteps(), copyJournal(tampered), snapshots = null)
                }
        }

    @Test
    fun `a run resumed from a snapshot counts the calls before it toward maxToolCalls`() =
        runTest(timeout = 30.seconds) {
            val journal = CountingJournal()
            val snapshots = WatchedSnapshots()
            val _ = crashWaitingForD(journal, snapshots)

            // a, b and c are behind the snapshot, never made again; d is the fourth call and e the fifth.
            val fromSnapshot = GatedSteps()
            val durable = DurableProgramRun(journal, RUN_ID, snapshots = snapshots)
            val resumed = runDurably(sequential, fromSnapshot, durable, CodeModeLimits(maxToolCalls = 4))

            // The refusal leaves the program's for…of, which psychoscript treats as a handler: an ExecutionFailure.
            assertTrue(
                resumed.startsWith("ExecutionFailure: Error: The program made more than 4 tool calls"),
                resumed,
            )
            assertEquals(listOf("d"), fromSnapshot.calls)
        }

    @Test
    fun `a call in flight at the snapshot runs once, and again live after a crash`() =
        runTest(timeout = 30.seconds) {
            val program =
                """
                const [a, b, c] = await Promise.all([
                  tools.step({ name: "a" }), tools.step({ name: "b" }), tools.step({ name: "c" }),
                ])
                return [a, b, c, await tools.step({ name: a + b + c })]
                """
            val journal = CountingJournal()
            val snapshots = WatchedSnapshots()
            val first = GatedSteps("c")
            val crashed = launch { val _ = runDurably(program, first, journal, snapshots) }
            // A snapshot of a and b, taken while c runs: c's call is dropped and made again, but its tool runs once.
            val _ = snapshots.puts.first { 2L in it }
            crashed.cancel()
            crashed.join()
            assertEquals(listOf("a", "b", "c"), first.calls.sorted())

            val second = GatedSteps()
            val resumed = runDurably(program, second, journal, snapshots)

            assertEquals("""["a","b","c","abc"]""", resumed)
            assertEquals(listOf("c", "abc"), second.calls)
        }

    @Test
    fun `a call in flight at the snapshot and journaled after it is answered from the journal after a crash`() =
        runTest(timeout = 30.seconds) {
            val program =
                """
                const [a, b, c] = await Promise.all([
                  tools.step({ name: "a" }), tools.step({ name: "b" }), tools.step({ name: "c" }),
                ])
                return [a, b, c, await tools.step({ name: a + b + c })]
                """
            val journal = CountingJournal()
            val snapshots = WatchedSnapshots()
            val first = GatedSteps("c", "abc")
            val crashed = launch { val _ = runDurably(program, first, journal, snapshots, snapshotEvery = 2) }
            val _ = snapshots.puts.first { 2L in it }
            first.open("c")
            val _ = first.started.first { "abc" in it }
            crashed.cancel()
            crashed.join()
            assertEquals(3, journal.appends.value)

            val second = GatedSteps()
            val resumed = runDurably(program, second, journal, snapshots)

            assertEquals("""["a","b","c","abc"]""", resumed)
            assertEquals(listOf("abc"), second.calls, "c was answered by the journal")
        }

    @Test
    fun `a snapshot taken while a call's failure ends the run doesn't hold that failure`() =
        runTest(timeout = 60.seconds) {
            // c fails at once, while the snapshot after b is being taken and before the run has been aborted.
            val wrong =
                (1..CRASHES).mapNotNull {
                    val journal = InMemoryJournalStore()
                    val snapshots = InMemorySnapshotStore()
                    val first = GatedSteps("c")
                    val _ = first.gates.getValue("c").completeExceptionally(ProcessDeath())
                    val _ =
                        JitteryDispatcher().use { jittery ->
                            assertFailsWith<ProcessDeath> {
                                withContext(jittery) { runFinishing(first, snapshots, journal) }
                            }
                        }

                    val second = GatedSteps()
                    val recovered = runFinishing(second, snapshots, journal)
                    (recovered to second.calls).takeIf { ended -> ended != """["a","b","c"]""" to listOf("c") }
                }

            assertEquals(emptyList(), wrong, "${wrong.size} of $CRASHES recoveries went wrong")
        }

    /** Crashes [sequential] with a snapshot, then recovers with the snapshot store [recovering] made from its one. */
    private suspend fun TestScope.recoverWith(recovering: suspend (ProgramSnapshot) -> SnapshotStore) {
        val journal = CountingJournal()
        val snapshots = WatchedSnapshots()
        val _ = crashWaitingForD(journal, snapshots)
        val saved = assertNotNull(snapshots.latest(RUN_ID, SNAPSHOT_BUILD))
        val replayed = runDurably(sequential, GatedSteps(), copyJournal(journal), snapshots = null)

        val steps = GatedSteps()
        val recovered = runDurably(sequential, steps, journal, recovering(saved))

        assertEquals(replayed, recovered)
        assertEquals(listOf("d", "e"), steps.calls)
    }

    private fun ProgramSnapshot.with(
        build: String = this.build,
        delivered: Long = this.delivered,
        bytes: ByteArray = this.bytes,
    ) = ProgramSnapshot(runId, build, delivered, bytes)

    @Test
    fun `a snapshot from another build is not used`() =
        runTest(timeout = 30.seconds) {
            recoverWith { saved ->
                // Stored under this build's name, so only psychoscript's check of the bytes can catch it.
                val other = SNAPSHOT_BUILD.replace(Regex("[0-9a-f]"), "0")
                val bytes = saved.bytes.replacing(SNAPSHOT_BUILD.encodeToByteArray(), other.encodeToByteArray())
                InMemorySnapshotStore().apply { put(saved.with(bytes = bytes)) }
            }
            recoverWith { saved -> InMemorySnapshotStore().apply { put(saved.with(build = "0.0.1+0000000000000000")) } }
        }

    @Test
    fun `corrupt snapshot bytes are not used`() =
        runTest(timeout = 30.seconds) {
            recoverWith { saved ->
                // A digit in psychoscript's state, which it keeps a hash of.
                val bytes = saved.bytes.copyOf()
                val state = bytes.indexOf(""""state":""".encodeToByteArray())
                val at = (state until bytes.size).first { bytes[it] in '0'.code.toByte()..'8'.code.toByte() }
                bytes[at] = (bytes[at] + 1).toByte()
                InMemorySnapshotStore().apply { put(saved.with(bytes = bytes)) }
            }
            recoverWith { saved -> InMemorySnapshotStore().apply { put(saved.with(bytes = ByteArray(16))) } }
        }

    @Test
    fun `a snapshot covering more than the journal holds is not used`() =
        runTest(timeout = 30.seconds) {
            recoverWith { saved -> InMemorySnapshotStore().apply { put(saved.with(delivered = 99)) } }
        }

    @Test
    fun `a snapshot store that fails to read replays the whole journal`() =
        runTest(timeout = 30.seconds) {
            recoverWith { WatchedSnapshots(failLatest = true) }
        }

    @Test
    fun `snapshots are deleted when the run finishes`() =
        runTest(timeout = 30.seconds) {
            val snapshots = WatchedSnapshots()
            val steps = GatedSteps("c")
            val run = launch { assertEquals("""["a","b","c"]""", runFinishing(steps, snapshots)) }
            val _ = snapshots.puts.first { it.isNotEmpty() }
            assertNotNull(snapshots.latest(RUN_ID, SNAPSHOT_BUILD))
            steps.open("c")
            run.join()

            assertNull(snapshots.latest(RUN_ID, SNAPSHOT_BUILD))
            assertEquals(1, snapshots.deletes.value)
        }

    @Test
    fun `a snapshot store that fails to save or delete does not fail the run`() =
        runTest(timeout = 30.seconds) {
            val snapshots = WatchedSnapshots(failPuts = true, failDeletes = true)
            val steps = GatedSteps("c")
            val run = launch { assertEquals("""["a","b","c"]""", runFinishing(steps, snapshots)) }
            val _ = snapshots.puts.first { it.isNotEmpty() }
            steps.open("c")
            run.join()

            assertEquals(1, snapshots.deletes.value)
        }

    private suspend fun runFinishing(
        steps: GatedSteps,
        snapshots: SnapshotStore,
        journal: JournalStore = InMemoryJournalStore(),
    ): String =
        runDurably(
            """
            const a = await tools.step({ name: "a" })
            const b = await tools.step({ name: "b" })
            return [a, b, await tools.step({ name: "c" })]
            """,
            steps,
            journal,
            snapshots,
        )

    @Test
    fun `a replay that waits for a call the program never makes fails instead of hanging`() =
        runTest(timeout = 30.seconds) {
            val program = """return await tools.step({ name: "a" })"""
            val store = InMemoryJournalStore()
            val header =
                JournalHeader(
                    RUN_ID,
                    programHash(program, listOf(GatedSteps().descriptor)),
                    randomSeed = 1,
                    startedAt = Instant.fromEpochMilliseconds(0),
                )
            val epoch = store.claim(header, epoch = null).epoch
            // Result 0 went to call 5, which this program never makes; call 0's result came second.
            store
                .recordCall(
                    RUN_ID,
                    epoch,
                    RecordedCall(5, 0, "step", """{"name":"x"}""", RecordedResult.Returned("\"x\"")),
                )
            store
                .recordCall(
                    RUN_ID,
                    epoch,
                    RecordedCall(0, 1, "step", """{"name":"a"}""", RecordedResult.Returned("\"a\"")),
                )

            val diverged =
                assertFailsWith<ReplayDivergedException> { runDurably(program, GatedSteps(), store, snapshots = null) }

            assertEquals(5, diverged.callIndex)
            assertNull(store.read(RUN_ID)?.programResultJson)
        }

    @Test
    fun `a replay whose order the program cannot follow fails instead of hanging`() =
        runTest(timeout = 30.seconds) {
            val program =
                """
                const a = await tools.step({ name: "a" })
                return [a, await tools.step({ name: "b" })]
                """
            val store = InMemoryJournalStore()
            val header =
                JournalHeader(
                    RUN_ID,
                    programHash(program.trimIndent(), listOf(GatedSteps().descriptor)),
                    randomSeed = 1,
                    startedAt = Instant.fromEpochMilliseconds(0),
                )
            val epoch = store.claim(header, epoch = null).epoch
            // b delivered before a: impossible for this program, though each call matches its record.
            store
                .recordCall(
                    RUN_ID,
                    epoch,
                    RecordedCall(1, 0, "step", """{"name":"b"}""", RecordedResult.Returned("\"b\"")),
                )
            store
                .recordCall(
                    RUN_ID,
                    epoch,
                    RecordedCall(0, 1, "step", """{"name":"a"}""", RecordedResult.Returned("\"a\"")),
                )

            val diverged =
                assertFailsWith<ReplayDivergedException> {
                    runDurably(program, GatedSteps(), store, InMemorySnapshotStore())
                }

            assertEquals(1, diverged.callIndex)
        }
}
