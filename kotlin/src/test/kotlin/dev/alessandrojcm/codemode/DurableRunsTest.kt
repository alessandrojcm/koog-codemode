package dev.alessandrojcm.codemode

import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.DurableRuns
import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.InMemorySnapshotStore
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramSnapshot
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import dev.alessandrojcm.codemode.durable.programHash
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val tools = Arithmetic().asTools()

private const val PROGRAM = "const x = await tools.plus({ a: 1, b: 2 })\nreturn await tools.plus({ a: x, b: 2 })"

class DurableRunsTest {
    private val journal = InMemoryJournalStore()
    private val snapshots = InMemorySnapshotStore()
    private val runs = DurableRuns(journal, snapshots)
    private val environment = RecordingEnvironment(Arithmetic())

    /** Runs [PROGRAM] durably as [runId], as the session's next agent run would, at [epoch] (`null` for the next). */
    private suspend fun execute(
        runId: String,
        epoch: Long? = null,
    ): ProgramResult =
        withContext(DurableProgramRun(journal, runId, epoch)) {
            CodeModeTool(tools).runForResult(PROGRAM, environment)
        }

    /** A run of [PROGRAM] that died after its first call, started at [startedAt]; returns its owner's epoch. */
    private suspend fun died(
        runId: String,
        startedAt: Instant = Instant.fromEpochMilliseconds(0),
    ): Long {
        val header =
            JournalHeader(
                runId,
                programHash(PROGRAM, tools.map { it.descriptor }),
                randomSeed = 1,
                startedAt = startedAt,
            )
        val epoch = journal.claim(header, epoch = null).epoch
        journal
            .recordCall(runId, epoch, RecordedCall(0, 0, "plus", """{"a":1,"b":2}""", RecordedResult.Returned("3.0")))
        return epoch
    }

    @Test
    fun `runsOf lists a session's runs with how they ended`() =
        runTest {
            val _ = execute("s1:call-2")
            val _ = died("s1:call-1")
            val _ = execute("s2:call-1")
            val _ = execute("s10:call-1")

            val listed = runs.runsOf("s1")

            assertEquals(listOf("s1:call-1", "s1:call-2"), listed.map { it.runId })
            val (running, finished) = listed
            assertNull(running.result)
            assertEquals(1, running.journal.calls.size)
            assertEquals(ProgramResult.Success(JsonPrimitive(5)), finished.result)
            assertFalse(finished.abandoned)
            assertEquals(Instant.fromEpochMilliseconds(0), running.startedAt)
        }

    @Test
    fun `an abandoned run fences out its owner, and its next execution fails with its calls instead of replaying`() =
        runTest {
            val stale = died("s:call-1")
            snapshots.put(ProgramSnapshot("s:call-1", "build", delivered = 1, bytes = byteArrayOf(1)))

            assertTrue(runs.abandon("s:call-1", "Stuck; start over."))

            val _ =
                assertFailsWith<FencedOutException> {
                    journal
                        .recordCall("s:call-1", stale, RecordedCall(1, 1, "plus", "{}", RecordedResult.Returned("0")))
                }
            assertNull(snapshots.latest("s:call-1", "build"), "its snapshots are deleted")
            val abandoned = runs.runsOf("s").single()
            assertTrue(abandoned.abandoned)
            val failure = assertIs<ProgramResult.Failure>(execute("s:call-1"))
            assertEquals(ProgramFailureKind.ABANDONED, failure.kind)
            assertEquals("Stuck; start over.", failure.message)
            assertEquals(listOf("plus"), failure.calls.map { it.tool })
            assertEquals(abandoned.result, failure)
            assertEquals(emptyList(), environment.calls.toList(), "the program didn't run again")
        }

    @Test
    fun `abandoning a finished run changes nothing, and a run never claimed can't be abandoned`() =
        runTest {
            val result = execute("s:call-1")

            assertFalse(runs.abandon("s:call-1"))

            assertEquals(result, runs.runsOf("s").single().result)
            val _ = assertFailsWith<IllegalStateException> { runs.abandon("s:missing") }
        }

    @Test
    fun `a run is deleted only once it has finished, and then runs again from the start`() =
        runTest {
            val _ = died("s:call-1")

            val _ = assertFailsWith<IllegalStateException> { runs.delete("s:call-1") }
            assertTrue(runs.abandon("s:call-1"))
            assertTrue(runs.delete("s:call-1"))
            assertFalse(runs.delete("s:call-1"))

            assertEquals(emptyList(), runs.runsOf("s"))
            assertEquals(ProgramResult.Success(JsonPrimitive(5)), execute("s:call-1"))
            assertEquals(2, environment.calls.size, "both calls ran again")
            assertEquals(1, journal.read("s:call-1")?.epoch)
        }

    @Test
    fun `deleteFinishedBefore deletes the finished runs that started before the cutoff`() =
        runTest {
            val _ = died("old:running", startedAt = Instant.fromEpochMilliseconds(1_000))
            val _ = died("old:abandoned", startedAt = Instant.fromEpochMilliseconds(1_000))
            assertTrue(runs.abandon("old:abandoned"))
            val _ = execute("new:finished")
            val cutoff = checkNotNull(journal.read("new:finished")).header.startedAt

            assertEquals(emptyList(), runs.deleteFinishedBefore(cutoff, sessionId = "new"))
            assertEquals(listOf("old:abandoned"), runs.deleteFinishedBefore(cutoff))

            assertEquals(setOf("old:running", "new:finished"), journal.listRunIds("").toSet())
            assertEquals(listOf("new:finished"), runs.deleteFinishedBefore(cutoff + 1.milliseconds))
            assertEquals(listOf("old:running"), journal.listRunIds(""))
        }

    @Test
    fun `runsOf tells sessions apart whatever their ids hold`() =
        runTest {
            val sessions = listOf("a", "a:b", "a\\", "a\\:b", "a:", ":")
            sessions.forEach { session -> val _ = execute(DurableRuns.runId(session, "call-1")) }

            sessions.forEach { session ->
                assertEquals(
                    listOf(DurableRuns.runId(session, "call-1")),
                    runs.runsOf(session).map { it.runId },
                    "runsOf(\"$session\")",
                )
            }
            assertEquals("order-42:call-1", DurableRuns.runId("order-42", "call-1"), "a plain session id is kept")
            assertEquals("a\\:b:c", DurableRuns.runId("a:b", "c"))
        }

    @Test
    fun `an execution whose explicit epoch an abandon overtook still gets the abandoned result`() =
        runTest {
            // A supervisor numbering its attempts ran attempt 1; an operator abandoned the run, taking epoch 2.
            val header =
                JournalHeader(
                    "s:call-1",
                    programHash(PROGRAM, tools.map { it.descriptor }),
                    randomSeed = 1,
                    startedAt = Instant.fromEpochMilliseconds(0),
                )
            val _ = journal.claim(header, epoch = 1)
            assertTrue(runs.abandon("s:call-1"))
            assertEquals(2, journal.read("s:call-1")?.epoch)

            val failure = assertIs<ProgramResult.Failure>(execute("s:call-1", epoch = 2))

            assertEquals(ProgramFailureKind.ABANDONED, failure.kind)
            assertEquals(emptyList(), environment.calls.toList())
        }

    @Test
    fun `an abandon that a delete overtakes leaves no run behind`() =
        runTest {
            val _ = died("s:call-1")
            // The run finishes and is deleted between the abandon's read and its claim.
            val racing =
                object : JournalStore by journal {
                    var raced = false

                    override suspend fun read(runId: String): Journal? =
                        journal.read(runId).also {
                            if (!raced) {
                                raced = true
                                journal.complete(runId, checkNotNull(it).epoch, "{}")
                                val _ = journal.delete(runId)
                            }
                        }
                }

            assertFalse(DurableRuns(racing, snapshots).abandon("s:call-1"))

            assertNull(journal.read("s:call-1"), "the journal the abandon's claim created is gone")
            assertEquals(ProgramResult.Success(JsonPrimitive(5)), execute("s:call-1"))
            assertEquals(1, journal.read("s:call-1")?.epoch)
        }

    @Test
    fun `deleteFinishedBefore deletes the deleted runs' snapshots`() =
        runTest {
            val _ = execute("s:call-1")
            snapshots.put(ProgramSnapshot("s:call-1", "build", delivered = 1, bytes = byteArrayOf(1)))

            assertEquals(listOf("s:call-1"), runs.deleteFinishedBefore(Instant.DISTANT_FUTURE))

            assertNull(snapshots.latest("s:call-1", "build"))
        }
}
