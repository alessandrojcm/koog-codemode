package dev.alessandrojcm.codemode.durable

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

private const val PROGRAM = "return tools.add({ a: 1, b: 2 })"

private fun add(
    b: ToolParameterType = ToolParameterType.Float,
    description: String = "Adds two numbers.",
    name: String = "add",
) = ToolDescriptor(
    name = name,
    description = description,
    requiredParameters =
        listOf(
            ToolParameterDescriptor("a", "First addend.", ToolParameterType.Float),
            ToolParameterDescriptor("b", "Second addend.", b),
        ),
)

private val echo =
    ToolDescriptor(
        "echo",
        "Echoes.",
        optionalParameters = listOf(ToolParameterDescriptor("s", "", ToolParameterType.String)),
    )

class ProgramHashTest {
    private val hash = programHash(PROGRAM, listOf(add(), echo))

    @Test
    fun `a change to a tool's name or a parameter's type changes the hash`() {
        assertNotEquals(hash, programHash(PROGRAM, listOf(add(b = ToolParameterType.Integer), echo)))
        assertNotEquals(
            hash,
            programHash(PROGRAM, listOf(add(b = ToolParameterType.List(ToolParameterType.Float)), echo)),
        )
        assertNotEquals(hash, programHash(PROGRAM, listOf(add(name = "plus"), echo)))
        assertNotEquals(hash, programHash(PROGRAM, listOf(add())))
    }

    @Test
    fun `a required parameter becoming optional changes the hash`() {
        val optional = ToolDescriptor("echo", "Echoes.", requiredParameters = echo.optionalParameters)

        assertNotEquals(hash, programHash(PROGRAM, listOf(add(), optional)))
    }

    @Test
    fun `the program text is part of the hash`() {
        assertNotEquals(hash, programHash("$PROGRAM;", listOf(add(), echo)))
    }

    @Test
    fun `descriptions and the order of tools do not change the hash`() {
        assertEquals(hash, programHash(PROGRAM, listOf(echo, add(description = "Sums two numbers."))))
    }

    @Test
    fun `nested object schemas count, but not the order of their properties`() {
        val point = { properties: List<ToolParameterDescriptor>, required: List<String> ->
            ToolDescriptor(
                "move",
                "Moves.",
                requiredParameters =
                    listOf(ToolParameterDescriptor("to", "", ToolParameterType.Object(properties, required))),
            )
        }
        val x = ToolParameterDescriptor("x", "", ToolParameterType.Integer)
        val y = ToolParameterDescriptor("y", "", ToolParameterType.Integer)
        val base = programHash(PROGRAM, listOf(point(listOf(x, y), listOf("x", "y"))))

        assertEquals(base, programHash(PROGRAM, listOf(point(listOf(y, x), listOf("y", "x")))))
        assertNotEquals(base, programHash(PROGRAM, listOf(point(listOf(x, y), listOf("x")))))
        assertNotEquals(base, programHash(PROGRAM, listOf(point(listOf(x), listOf("x")))))
    }
}
