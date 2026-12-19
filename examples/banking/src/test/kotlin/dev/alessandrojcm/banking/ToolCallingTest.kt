package dev.alessandrojcm.banking

import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val transferToolNames =
    listOf("getContacts", "getBalance", "getDefaultCurrency", "getExchangeRate", "chooseRecipient", "sendMoney")

/** The "before" mode, and the comparison's measured run and correctness check, on mock LLMs. */
class ToolCallingTest {
    @Test
    fun `a tool-calling transfer calls sendMoney itself, which sends once without a call key`() =
        runTest {
            val payments = Payments()
            val toolsOffered = mutableListOf<List<String>>()
            val toolsStarted = ConcurrentLinkedQueue<String>()
            val llm =
                getMockExecutor {
                    mockLLMAnswer(classification(TRANSFER)) onRequestContains "requestType"
                    mockToolCallingDemo()
                }

            val answer =
                bankingAgent(llm, mockLLM, payments = payments, mode = BankingMode.TOOL_CALLING) {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name } }
                        onToolCallStarting { toolsStarted += it.toolName }
                    }
                }.use { it.run(TRANSFER_REQUEST) }

            assertEquals(TRANSFER_ANSWER, answer)
            // The transfers subgraph shows the LLM the leaf tools, not a code-mode tool, nor the analysis tools.
            val expected = transferToolNames.sorted()
            assertEquals(listOf(expected, expected), toolsOffered.takeLast(2).map { it.sorted() })
            assertEquals(listOf("sendMoney"), toolsStarted.toList())
            val transfer = payments.applied.single()
            assertTrue(transfer.callKey.startsWith("unkeyed:"), transfer.callKey)
            assertEquals(Transfer(transfer.callKey, USER_ID, 25.0, 100, "Concert tickets"), transfer)
        }

    @Test
    fun `a tool-calling analysis reads the transactions as text and sums them with sumArray`() =
        runTest {
            val toolsOffered = mutableListOf<List<String>>()
            val toolResults = ConcurrentLinkedQueue<Pair<String, String>>()
            val llm =
                getMockExecutor {
                    mockLLMAnswer(classification(ANALYSIS)) onRequestContains "requestType"
                    mockToolCallingDemo()
                }

            val answer =
                bankingAgent(llm, mockLLM, mode = BankingMode.TOOL_CALLING) {
                    handleEvents {
                        onLLMCallStarting { event -> toolsOffered += event.tools.map { it.name } }
                        onToolCallCompleted { toolResults += it.toolName to it.toolResult?.toString().orEmpty() }
                    }
                }.use { it.run(ANALYSIS_REQUEST) }

            assertEquals(ANALYSIS_ANSWER, answer)
            assertEquals(listOf("getTransactions", "sumArray"), toolsOffered.last().sorted())
            assertEquals(listOf("getTransactions", "sumArray"), toolResults.map { it.first })
            val (transactions, sum) = toolResults.map { it.second }
            assertEquals(12, transactions.lines().size, transactions)
            assertTrue("Sum: $517.64" in sum, sum)
        }

    @Test
    fun `the demo's restaurant spending is summed from the domain data`() {
        assertEquals(517.64, expectedRestaurantSpending, 0.001)
    }

    @Test
    fun `a demo run is correct when it sent 25 to Alice once and states the restaurant total`() {
        val toAlice = Transfer("key-1", USER_ID, 25.0, 100, "Concert tickets")
        assertTrue(demoCorrect(listOf(toAlice), ANALYSIS_ANSWER))
        assertTrue(demoCorrect(listOf(toAlice), "Total: 517.64 USD"))
        // Nothing sent, sent twice, or sent to someone else or the wrong amount.
        assertFalse(demoCorrect(emptyList(), ANALYSIS_ANSWER))
        assertFalse(demoCorrect(listOf(toAlice, toAlice.copy(callKey = "key-2")), ANALYSIS_ANSWER))
        assertFalse(demoCorrect(listOf(toAlice.copy(recipientId = 101)), ANALYSIS_ANSWER))
        assertFalse(demoCorrect(listOf(toAlice.copy(amount = 52.0)), ANALYSIS_ANSWER))
        // A wrong total, or the right digits inside another number.
        assertFalse(demoCorrect(listOf(toAlice), "You spent $517.65 on restaurants."))
        assertFalse(demoCorrect(listOf(toAlice), "You spent $1,517.64 on restaurants."))
        assertFalse(demoCorrect(listOf(toAlice), "You spent $517.645 on restaurants."))
    }

    @Test
    fun `Compare's run measures the demo in both modes`() =
        runTest {
            val toolCalling =
                measuredDemo(
                    getMockExecutor {
                        mockDemoClassifications()
                        mockToolCallingDemo()
                        mockLLMAnswer("unexpected request").asDefaultResponse
                    },
                    mockLLM,
                    BankingMode.TOOL_CALLING,
                )

            assertTrue(toolCalling.outcome.correct, toolCalling.outcome.answer)
            // Per request: classify, then the tool calls and the answer. Transfer: 2 calls; analysis: 3.
            assertEquals(7, toolCalling.stats.llmCallCount)
            assertEquals(3, toolCalling.stats.llmToolCallCount)
            assertEquals(
                mapOf("getTransactions" to 1, "sendMoney" to 1, "sumArray" to 1),
                toolCalling.stats.toolRunsByName,
            )

            val codeMode =
                measuredDemo(
                    getMockExecutor {
                        mockDemoClassifications()
                        mockLLMProgram(TRANSFER_PROGRAM, toolName = TRANSFER_CODE) onRequestEquals
                            transferTask(TRANSFER)
                        mockLLMAnswer(TRANSFER_ANSWER) onRequestContains "Money was sent"
                        mockLLMProgram(ANALYSIS_PROGRAM, toolName = ANALYSIS_CODE) onRequestEquals
                            analysisTask(ANALYSIS)
                        mockLLMAnswer(ANALYSIS_ANSWER) onRequestContains "517.64"
                        mockLLMAnswer("unexpected request").asDefaultResponse
                    },
                    mockLLM,
                    BankingMode.CODE_MODE,
                )

            assertTrue(codeMode.outcome.correct, codeMode.outcome.answer)
            // Per request: classify, the program, and the answer.
            assertEquals(6, codeMode.stats.llmCallCount)
            assertEquals(2, codeMode.stats.llmToolCallCount)
            assertEquals(
                mapOf(
                    ANALYSIS_CODE to 1,
                    TRANSFER_CODE to 1,
                    "getContacts" to 1,
                    "getTransactions" to 1,
                    "sendMoney" to 1,
                ),
                codeMode.stats.toolRunsByName,
            )
        }
}
