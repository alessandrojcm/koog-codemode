package dev.alessandrojcm.codemode

import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.RecordedResult
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

private const val EMOJI = "\uD83D\uDE00"
private const val HALF = "\uD83D"
private const val REPLACED = "\uFFFD"

/** Cuts text by its length in chars, as tools do, which may cut an emoji in two. */
@LLMDescription("Cuts text")
class Cutter : ToolSet {
    @LLMDescription("The first n chars of a text ending in an emoji.")
    @Tool
    fun cut(n: Int): String = "ab$EMOJI".take(n)

    @LLMDescription("Fails with the first n chars of the text.")
    @Tool
    fun fail(n: Int): String = error("ab$EMOJI".take(n))
}

class WellFormedTest {
    private val codeMode = CodeModeTool(Cutter().asTools())
    private val environment = RecordingEnvironment(Cutter())

    @Test
    fun `only unpaired surrogates are replaced`() {
        val text = "a\u0000é$EMOJI"
        assertSame(text, text.wellFormed())
        assertEquals("", "".wellFormed())
        assertEquals("ab\uFFFD", "ab$HALF".wellFormed())
        assertEquals("\uFFFDab", "\uDE00ab".wellFormed())
        assertEquals("\uFFFD$EMOJI\uFFFD", "$HALF$EMOJI\uDE00".wellFormed())
    }

    @Test
    fun `a program gets a tool's result, failure and inputs though they hold half an emoji`() =
        runTest {
            val program =
                """
                const failure = await tools.fail({ n: 3 }).catch((e) => e.message.includes("ab$REPLACED"))
                return [await tools.cut({ n: 4 }), await tools.cut({ n: 3 }), failure, inputs.text, "$HALF"]
                """.trimIndent()

            val result = codeMode.run(program, environment, JsonObject(mapOf("text" to JsonPrimitive("x$HALF"))))

            assertEquals("""["ab$EMOJI","ab$REPLACED",true,"x$REPLACED","$REPLACED"]""", result.render())
        }

    @Test
    fun `a durable run goes on after a result holding half an emoji, and journals what the program got`() =
        runTest {
            val store = InMemoryJournalStore()

            val result =
                withContext(DurableProgramRun(store, "run")) {
                    codeMode.runForResult(
                        "return [await tools.cut({ n: 3 }), await tools.cut({ n: 1 })]",
                        environment,
                    )
                }

            assertEquals("""["ab$REPLACED","a"]""", result.render())
            assertEquals(
                listOf("\"ab\uFFFD\"", "\"a\"").map(RecordedResult::Returned),
                store.read("run")?.calls?.map { it.result },
            )
        }
}
