package dev.alessandrojcm.banking

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.ProgramFailureException
import dev.alessandrojcm.codemode.ProgramFailureKind
import dev.alessandrojcm.codemode.durable.DurableStorage
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.supervision.LocalSupervisor
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val TRANSFER_REQUEST = "Send 25 euros to Alice for concert tickets."
private val TRANSFER = ClassifiedBankRequest(RequestType.Transfer, "Send 25 EUR to Alice for concert tickets")
private const val TRANSFER_ANSWER = "Sent €25.00 to Alice Smith for concert tickets. Task completed successfully."

private const val ANALYSIS_REQUEST = "How much have I spent on restaurants this month?"
private val ANALYSIS = ClassifiedBankRequest(RequestType.Analytics, "Total Food & Dining spending in May 2025")
private const val ANALYSIS_ANSWER = "You spent $517.64 on restaurants this month. Task completed successfully."

private const val SESSION = "session-1"
private const val RUN_CODE_CALL_ID = "call-1"

/** A durable program run's id: the session id, then the id of the `run_code` call. */
private const val RUN_ID = "$SESSION:$RUN_CODE_CALL_ID"

/** What a model would write for [TRANSFER]: resolve the recipient from the contacts, then send once. */
private val TRANSFER_PROGRAM =
    """
    const contacts = (await tools.getContacts({ userId: 123 })).split("\n")
    const matches = contacts.filter((line) => line.includes("Alice"))
    if (matches.length !== 1) return { candidates: matches }
    const recipientId = Number(matches[0].split(":")[0])
    return await tools.sendMoney({
      senderId: 123, amount: 25, recipientId, purpose: "Concert tickets", confirmed: true,
    })
    """.trimIndent()

/** What a model would write for [ANALYSIS]: one fetch, then the aggregation over all the rows in the program. */
private val ANALYSIS_PROGRAM =
    """
    const txns = await tools.getTransactions({
      userId: 123, category: "Food & Dining", startDate: "2025-05-01", endDate: "2025-05-31",
    })
    const total = txns.reduce((sum, t) => sum + t.amount, 0)
    const largest = txns.reduce((a, b) => (b.amount > a.amount ? b : a))
    return { count: txns.length, total: total.toFixed(2), largest: largest.merchant }
    """.trimIndent()

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/**
 * An LLM that classifies the request as [classified], answers the routed subgraph's [task] with a call of its
 * code-mode tool running [program], and gives [answer] once the program's output contains [outputMarker].
 *
 * The classification turn is matched on its schema: Koog's structured request appends the output instructions, which
 * name the fields, as a user message after the request, and the mock matches on the last message.
 */
private fun mockLLM(
    classified: ClassifiedBankRequest,
    task: String,
    program: String,
    outputMarker: String,
    answer: String,
): PromptExecutor =
    getMockExecutor {
        val json = """{"requestType":"${classified.requestType}","userRequest":"${classified.userRequest}"}"""
        mockLLMAnswer(json) onRequestContains "requestType"
        val codeModeTool = if (classified.requestType == RequestType.Transfer) TRANSFER_CODE else ANALYSIS_CODE
        mockLLMProgram(program, RUN_CODE_CALL_ID, codeModeTool) onRequestEquals task
        mockLLMAnswer(answer) onRequestContains outputMarker
        mockLLMAnswer("unexpected request").asDefaultResponse
    }

private fun transferLLM() =
    mockLLM(TRANSFER, transferTask(TRANSFER), TRANSFER_PROGRAM, "Money was sent", TRANSFER_ANSWER)

class BankingAgentTest {
    @Test
    fun `a transfer is routed to code mode, where one program finds the recipient and sends the money`() =
        runTest {
            val payments = Payments()
            val toolsOffered = mutableListOf<List<String>>()
            val toolsStarted = ConcurrentLinkedQueue<String>()

            val result =
                bankingAgent(transferLLM(), model, payments = payments) {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name } }
                        onToolCallStarting { toolsStarted += it.toolName }
                    }
                }.use { it.run(TRANSFER_REQUEST) }

            assertEquals(TRANSFER_ANSWER, result)
            // The transfers subgraph shows the LLM only its code-mode tool: once for the program, once for its result.
            assertEquals(listOf(listOf(TRANSFER_CODE), listOf(TRANSFER_CODE)), toolsOffered.takeLast(2))
            assertEquals(listOf(TRANSFER_CODE, "getContacts", "sendMoney"), toolsStarted.toList())
            // Without DurableCodeMode a program run's id is random, so only the call key's tail is predictable:
            // sendMoney is the program's second call, call id 1.
            val transfer = payments.applied.single()
            assertTrue(transfer.callKey.endsWith(":1"), transfer.callKey)
            assertEquals(Transfer(transfer.callKey, USER_ID, 25.0, 100, "Concert tickets"), transfer)
        }

    @Test
    fun `an analysis is routed to code mode, where one program aggregates every matching transaction`() =
        runTest {
            val toolsStarted = ConcurrentLinkedQueue<String>()
            val toolResults = ConcurrentLinkedQueue<Pair<String, String>>()
            val llm =
                mockLLM(ANALYSIS, analysisTask(ANALYSIS), ANALYSIS_PROGRAM, "517.64", ANALYSIS_ANSWER)

            val result =
                bankingAgent(llm, model) {
                    handleEvents {
                        onToolCallStarting { toolsStarted += it.toolName }
                        onToolCallCompleted { toolResults += it.toolName to it.toolResult?.toString().orEmpty() }
                    }
                }.use { it.run(ANALYSIS_REQUEST) }

            assertEquals(ANALYSIS_ANSWER, result)
            // Twelve restaurant transactions, one tool call: the program did the rest.
            assertEquals(listOf(ANALYSIS_CODE, "getTransactions"), toolsStarted.toList())
            val output = toolResults.toMap().getValue(ANALYSIS_CODE)
            assertTrue(""""count":12""" in output && """"total":"517.64"""" in output, output)
            assertTrue(""""largest":"Red Lobster"""" in output, output)
        }

    @Test
    fun `a tool's validation failure reaches the program as an Error, and an uncaught one reaches the LLM`() =
        runTest {
            val completed = ConcurrentLinkedQueue<String>()
            val failed = ConcurrentLinkedQueue<Pair<String, Throwable?>>()
            val program = """return await tools.getTransactions({ category: "Restaurants" })"""
            val llm = mockLLM(ANALYSIS, analysisTask(ANALYSIS), program, "Invalid category", "Sorry.")

            val result =
                bankingAgent(llm, model) {
                    handleEvents {
                        onToolCallCompleted { completed += it.toolName }
                        onToolCallFailed { failed += it.toolName to it.error }
                    }
                }.use { it.run(ANALYSIS_REQUEST) }

            assertEquals("Sorry.", result)
            // Uncaught, the tool's failure fails the program, and so the run_code call.
            assertTrue(ANALYSIS_CODE !in completed, "$completed")
            val error = failed.toMap().getValue(ANALYSIS_CODE)
            val failure = assertIs<ProgramFailureException>(error).result
            assertEquals(ProgramFailureKind.EXECUTION_FAILURE, failure.kind)
            // The LLM reads the error's kind, the tool's message and where in the program it was thrown.
            val output = failure.render()
            assertTrue(output.startsWith("ExecutionFailure: Error: Invalid category: Restaurants."), output)
            assertTrue("at <program>:1:14" in output, output)
        }

    @Test
    fun `an analysis program can't send money, since its code-mode tool doesn't give it sendMoney`() =
        runTest {
            val payments = Payments()
            val failed = ConcurrentLinkedQueue<Throwable?>()
            val program =
                """return await tools.sendMoney({ senderId: 123, amount: 25, recipientId: 100, purpose: "x", confirmed: true })"""
            val llm = mockLLM(ANALYSIS, analysisTask(ANALYSIS), program, "is not a function", "Sorry.")

            val result =
                bankingAgent(llm, model, payments = payments) {
                    handleEvents { onToolCallFailed { failed += it.error } }
                }.use { it.run(ANALYSIS_REQUEST) }

            assertEquals("Sorry.", result)
            assertEquals(emptyList(), payments.applied)
            val failure = assertIs<ProgramFailureException>(failed.single()).result
            assertTrue(
                failure.message
                    .startsWith("TypeError: tools.sendMoney is not a function. The tools are getTransactions"),
                failure.message,
            )
        }

    @Test
    fun `the live-run path runs the demo transfer end to end`() =
        runTest {
            val answers = runDemo(transferLLM(), model, LLMParams(temperature = 0.0), demoPrompts.take(1))

            assertEquals(listOf(TRANSFER_ANSWER), answers)
        }

    @Test
    fun `a transfer interrupted after it was applied is not applied again when the supervisor retries`() =
        runTest {
            val journal = InMemoryJournalStore()
            val payments = Payments()
            val llmCalls = AtomicInteger()
            val sendMoneyRuns = ConcurrentLinkedQueue<String>()
            val reports = ConcurrentLinkedQueue<ProgramRunReport>()
            val banking =
                DurableBanking(
                    executor = transferLLM(),
                    model = model,
                    params = LLMParams(temperature = 0.0),
                    payments = payments,
                    durability =
                        BankingDurability(
                            DurableStorage(CrashesAfterFirstSendMoney(journal), InMemoryPersistenceStorageProvider()),
                            onProgramRun = { reports += it },
                        ),
                ) {
                    handleEvents {
                        onLLMCallStarting { llmCalls.incrementAndGet() }
                        onToolCallStarting { if (it.toolName == "sendMoney") sendMoneyRuns += it.toolCallId }
                    }
                }

            val answer = LocalSupervisor(maxAttempts = 2).run(banking.supervised, SESSION, TRANSFER_REQUEST)

            assertEquals(TRANSFER_ANSWER, answer)
            // sendMoney ran in both attempts, with the same call key, and the payments sent it once.
            assertEquals(2, sendMoneyRuns.size)
            assertEquals(1, sendMoneyRuns.toSet().size, "both runs carry the same call key: $sendMoneyRuns")
            assertEquals(sendMoneyRuns.first(), payments.applied.single().callKey)
            // The retry resumed from the checkpoint: no new classification and no new program, just the result.
            assertEquals(3, llmCalls.get(), "classify + program on attempt 1, send results on attempt 2")
            // The second attempt replayed getContacts from the journal and ran only sendMoney live.
            val (crashed, recovered) = reports.toList()
            assertIs<SimulatedCrash>(crashed.failure)
            assertEquals(1, crashed.liveCalls)
            assertEquals(1, recovered.replayedCalls)
            assertEquals(1, recovered.liveCalls)
            val journaled = checkNotNull(journal.read(RUN_ID))
            assertEquals(listOf("getContacts", "sendMoney"), journaled.calls.map { it.tool })
            assertTrue(
                "Money was sent" in
                    journaled.calls
                        .last()
                        .result
                        .toString(),
            )
        }
}

/** The node running the program "died" between applying a transfer and journaling its result. */
private class SimulatedCrash : IllegalStateException("simulated crash after the transfer was applied")

/**
 * A [JournalStore] whose first append of a `sendMoney` result fails: the tool has applied its effect, but its result
 * never reaches the journal. That is the window in which a durable run runs a call again on recovery, and the window
 * the call key exists for.
 */
private class CrashesAfterFirstSendMoney(
    private val delegate: JournalStore,
) : JournalStore by delegate {
    private val crashed = AtomicBoolean()

    override suspend fun recordCall(
        runId: String,
        epoch: Long,
        call: RecordedCall,
    ) {
        if (call.tool == "sendMoney" && crashed.compareAndSet(false, true)) throw SimulatedCrash()
        delegate.recordCall(runId, epoch, call)
    }
}
