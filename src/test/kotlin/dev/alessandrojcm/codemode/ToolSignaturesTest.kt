package dev.alessandrojcm.codemode

import ai.koog.agents.core.tools.SimpleTool
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.validate
import ai.koog.serialization.typeToken
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ai.koog.agents.core.tools.annotations.Tool as KoogTool

@Serializable
enum class Mood { HAPPY, SAD }

@Serializable
data class Reading(
    val mood: Mood,
    val score: Double,
    val tags: List<String>,
    val note: String? = null,
)

@Serializable
sealed interface Shape {
    @Serializable
    data class Circle(
        val radius: Double,
    ) : Shape

    @Serializable
    data object Dot : Shape
}

@Serializable
data class Tree(
    val label: String,
    val children: List<Tree>,
)

@Serializable
data class Deep(
    val a: Level1,
)

@Serializable
data class Level1(
    val b: Level2,
)

@Serializable
data class Level2(
    val c: Level3,
)

@Serializable
data class Level3(
    val d: Int,
)

@Serializable
data class Item(
    val name: String,
    val price: Double,
)

/** Tools whose results have every kind of shape a description renders. */
@LLMDescription("Results")
class Results(
    private val count: Int? = null,
) : ToolSet {
    @KoogTool
    @LLMDescription("Reads the mood.")
    fun read(): Reading = Reading(Mood.HAPPY, 1.0, emptyList())

    @KoogTool
    fun shape(): Shape = Shape.Dot

    @KoogTool
    fun tree(): Tree = Tree("root", emptyList())

    @KoogTool
    fun counts(): Map<String, Int> = emptyMap()

    @KoogTool
    fun deep(): Deep = Deep(Level1(Level2(Level3(1))))

    @KoogTool
    fun nothing() {
        check(count == null || count >= 0)
    }

    @KoogTool
    fun anything(): JsonElement = JsonPrimitive(1)

    @KoogTool
    fun maybe(): Int? = count
}

/** A tool whose result type has no serializer. */
class Opaque : Tool<Opaque.Args, Any>(typeToken<Args>(), typeToken<Any>(), "opaque", "Returns something.") {
    @Serializable
    data class Args(
        val id: String,
    )

    override suspend fun execute(args: Args): Any = args.id
}

/** A [SimpleTool], whose result is a string. */
class Echo : SimpleTool<Echo.Args>(typeToken<Args>(), "echo", "Echoes its text.") {
    @Serializable
    data class Args(
        val text: String,
    )

    override suspend fun execute(args: Args): String = args.text
}

/** Takes nested arguments, so that a mismatch has a path, and an argument with a default. */
@LLMDescription("Orders")
class Orders : ToolSet {
    @KoogTool
    @LLMDescription("Totals an order.")
    fun total(
        items: List<Item>,
        discount: Int,
    ): Double = items.sumOf { it.price } - discount

    @KoogTool
    @LLMDescription("Looks an order up; fails for an unknown one.")
    fun lookup(
        id: String,
        verbose: Boolean = false,
    ): String {
        validate(id == "known") { "Unknown order $id." }
        return if (verbose) "the known order, in full" else "the known order"
    }
}

class ToolSignaturesTest {
    private fun describe(vararg tools: ToolBase<*, *>): String = CodeModeTool(tools.toList()).descriptor.description

    /** Runs [program] against [tools] in Koog's own environment; returns what the LLM would read. */
    private suspend fun run(
        program: String,
        tools: List<ToolBase<*, *>>,
    ): String =
        withContext(CodeModeEnvironment(RecordingEnvironment(tools))) {
            CodeModeTool(tools).run(CodeModeTool.Args(program.trimIndent())).render()
        }

    private suspend fun run(
        program: String,
        toolSet: ToolSet,
    ): String = run(program, toolSet.asTools())

    @Test
    fun `each tool is a signature with its result type, its description, and its arguments' descriptions`() {
        val description = describe(*Arithmetic().asTools().toTypedArray())

        assertTrue(
            """
            - tools.plus({ a: number, b: number }): Promise<number> // Adds two numbers.
                a: First addend.
                b: Second addend.
            """.trimIndent() in description,
            description,
        )
    }

    @Test
    fun `result types render from the tool's result serializer`() {
        val description = describe(*Results().asTools().toTypedArray(), Echo())

        listOf(
            """tools.read(): Promise<{ mood: "HAPPY" | "SAD", score: number, tags: Array<string>, """ +
                """note?: string | null }> // Reads the mood.""",
            """tools.shape(): Promise<{ type: "dev.alessandrojcm.codemode.Shape.Circle", radius: number } | """ +
                """{ type: "dev.alessandrojcm.codemode.Shape.Dot" }>""",
            // The recursion is unknown rather than spelled out forever.
            "tools.tree(): Promise<{ label: string, children: Array<unknown> }>",
            "tools.counts(): Promise<Record<string, number>>",
            // Objects past three deep are only `object`.
            "tools.deep(): Promise<{ a: { b: { c: object } } }>",
            "tools.nothing(): Promise<{}>",
            "tools.anything(): Promise<unknown>",
            "tools.maybe(): Promise<number | null>",
            "tools.echo({ text: string }): Promise<string> // Echoes its text.",
        ).forEach { signature -> assertTrue(signature in description, "$signature\nin\n$description") }
    }

    @Test
    fun `a result type without a serializer is unknown`() {
        assertTrue("- tools.opaque({ id: string }): Promise<unknown> // Returns something." in describe(Opaque()))
    }

    @Test
    fun `a mistyped argument throws in the program, naming it and the type it should have`() =
        runTest {
            val result =
                run(
                    """
                    try {
                      await tools.plus({ a: 1, b: "two" })
                    } catch (error) {
                      return [error instanceof Error, error.message]
                    }
                    """,
                    Arithmetic(),
                )

            assertEquals(
                """[true,"tools.plus({ a: number, b: number }) was called with arguments that don't match its """ +
                    """signature: \"b\" must be number, got \"two\" (string)."]""",
                result,
            )
        }

    @Test
    fun `missing and unknown arguments are named, and nested ones by their path`() =
        runTest {
            val missing = run("return tools.plus({ a: 1, c: 2 })", Arithmetic())
            val nested =
                run("return tools.total({ items: [{ name: 'a', price: 1 }, { name: 'b' }], discount: 0.5 })", Orders())

            assertEquals(
                "ExecutionFailure: Error: tools.plus({ a: number, b: number }) was called with arguments that don't " +
                    """match its signature: "b" is missing (number); "c" is not an argument.""" +
                    "\n    at <program>:1:8",
                missing.substringBefore("\n\n"),
            )
            assertTrue(
                """"items[1].price" is missing (number); "discount" must be an integer, got 0.5 (number).""" in nested,
                nested,
            )
            // Kotlin names don't reach the LLM.
            assertFalse("kotlin" in missing + nested, missing + nested)
        }

    @Test
    fun `an unknown argument a tool's decoder refuses is named on its own`() =
        runTest {
            val result =
                run("return tools.echo({ text: 'hi', loud: true })", listOf(Echo()))

            assertTrue(
                result.startsWith(
                    "ExecutionFailure: Error: tools.echo({ text: string }) was called with arguments that don't " +
                        """match its signature: "loud" is not an argument.""",
                ),
                result,
            )
        }

    @Test
    fun `a tool's own failure keeps its message, even with an argument left out that has a default`() =
        runTest {
            // Koog marks `verbose` required, though it has a default; the call runs, and fails for its own reason.
            val result = run("try { await tools.lookup({ id: 'other' }) } catch (e) { return e.message }", Orders())
            val divided = run("try { await tools.divide({ a: 1, b: 0 }) } catch (e) { return e.message }", Arithmetic())

            assertEquals("\"Unknown order other.\"", result)
            assertEquals("\"Division by zero\"", divided)
        }

    @Test
    fun `calling a tool that doesn't exist lists the tools that do`() =
        runTest {
            val result = run("return tools.times({ a: 1, b: 2 })", Arithmetic())

            assertTrue(
                result.startsWith(
                    "ExecutionFailure: TypeError: tools.times is not a function. " +
                        "The tools are divide, minus, multiply, plus.",
                ),
                result,
            )
        }
}
