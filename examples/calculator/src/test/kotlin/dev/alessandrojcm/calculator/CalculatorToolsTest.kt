package dev.alessandrojcm.calculator

import ai.koog.agents.core.tools.ToolException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class CalculatorToolsTest {
    private val tools = CalculatorTools()

    @Test
    fun `tools return numbers`() {
        assertEquals(30.0, tools.plus(10.0, 20.0))
        assertEquals(-9.0, tools.minus(2.0, 11.0))
        assertEquals(300.0, tools.multiply(30.0, 10.0))
        assertEquals(-100.0 / 3, tools.divide(300.0, -9.0))
    }

    @Test
    fun `division by zero fails validation`() {
        listOf(0.0, 1e-13).forEach { divisor ->
            val error = assertFailsWith<ToolException> { tools.divide(1.0, divisor) }
            assertEquals(DIVISION_BY_ZERO_ERROR, error.message)
        }
    }
}
