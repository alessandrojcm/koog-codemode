package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.context.agentInput
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.serialization.JSONElement
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.durable.programHash
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

/**
 * What an input holds besides a list: an object with a default, encoded as Koog's default JSON does, which leaves the
 * default out (the description shows it as optional).
 */
@Serializable
private data class Totals(
    val count: Int,
    val unit: String = "words",
)

private val words =
    ProgramInput<List<String>>("words", "The question's words, in order.") { it.agentInput<String>().split(" ") }
private val totals =
    ProgramInput("totals", "How many words there are.") { Totals(it.agentInput<String>().split(" ").size) }

class ProgramInputTest {
    @Test
    fun `a program reads its inputs from the global inputs, computed from the agent's input for each run`() =
        runTest {
            val codeMode = CodeModeTool(Arithmetic().asTools(), inputs = listOf(words, totals))
            val program =
                """
                const lengths = inputs.words.map((w) => w.length)
                return { lengths, count: inputs.totals.count, unit: inputs.totals.unit, sum: await tools.plus({ a: lengths[0], b: lengths[1] }) }
                """.trimIndent()
            val results = ConcurrentLinkedQueue<JSONElement>()
            val executor =
                getMockExecutor {
                    mockLLMProgram(program) onRequestEquals "one three"
                    mockLLMProgram(program) onRequestEquals "seven eleven"
                    mockLLMAnswer("done").asDefaultResponse
                }

            listOf("one three", "seven eleven").forEach { question ->
                val _ =
                    AIAgent(
                        promptExecutor = executor,
                        agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 10),
                        strategy = codeModeStrategy(codeMode),
                        toolRegistry = codeMode.toolRegistry,
                        installFeatures = {
                            handleEvents {
                                onToolCallCompleted { event ->
                                    if (event.toolName ==
                                        CodeModeTool.DEFAULT_NAME
                                    ) {
                                        results += checkNotNull(event.toolResult)
                                    }
                                }
                            }
                        },
                    ).use { it.run(question) }
            }

            assertEquals(
                listOf(
                    """{"lengths":[3,5],"count":2,"sum":8}""",
                    """{"lengths":[5,6],"count":2,"sum":11}""",
                ),
                results.map { ProgramResult.of(it).decodeValue<JsonObject>().toString() },
            )
        }

    @Test
    fun `run_code's description lists the inputs with their types, and tells the LLM to read them`() {
        val description = CodeModeTool(Arithmetic().asTools(), inputs = listOf(words, totals)).descriptor.description

        assertTrue(
            """
            The program has these inputs in the read-only global `inputs`. Read them from there instead of writing their values into the program:
            - inputs.words: Array<string> // The question's words, in order.
            - inputs.totals: { count: number, unit?: string } // How many words there are.
            """.trimIndent() in description,
            description,
        )
        assertTrue("inputs" !in CodeModeTool(Arithmetic().asTools()).descriptor.description)
    }

    @Test
    fun `an input's name must be an identifier, and a code-mode tool's inputs must have distinct names`() {
        listOf("", "1st", "a-b", "a b", "inputs.x").forEach { name ->
            val _ = assertFailsWith<IllegalArgumentException>(name) { ProgramInput(name, "") { 1 } }
        }
        val _ = ProgramInput("_\$ok1", "") { 1 }

        val _ =
            assertFailsWith<IllegalArgumentException> {
                CodeModeTool(Arithmetic().asTools(), inputs = listOf(words, words))
            }
    }

    @Test
    fun `durable inputs hash as the program sees them`() {
        val tools = Arithmetic().asTools().map { it.descriptor }
        val a = buildJsonObject { put("x", 1) }
        val b = buildJsonObject { put("x", JsonPrimitive(2)) }

        val hashes =
            listOf(
                programHash("return 1", tools),
                programHash("return 1", tools, a),
                programHash("return 1", tools, b),
            )

        assertEquals(3, hashes.distinct().size)
        assertEquals(hashes[1], programHash("return 1", tools, buildJsonObject { put("x", 1) }))
    }
}
