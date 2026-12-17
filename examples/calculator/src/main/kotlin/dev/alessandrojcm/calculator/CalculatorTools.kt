package dev.alessandrojcm.calculator

import ai.koog.agents.core.tools.ToolException
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.validate
import kotlin.math.abs

private const val ZERO_DIVISOR_TOLERANCE = 1e-12

internal const val DIVISION_BY_ZERO_ERROR = "Division by zero"

/**
 * Small, pure arithmetic tools. Results are numbers, so a code-mode program can pass one tool's result straight to the
 * next. A tool that cannot compute throws [ToolException], which Koog reports to the LLM and code mode throws in the
 * program.
 */
@LLMDescription("Tools for basic calculator operations")
class CalculatorTools : ToolSet {
    @LLMDescription("Adds two numbers and returns their sum.")
    @Tool
    fun plus(
        @LLMDescription("First addend.") a: Double,
        @LLMDescription("Second addend.") b: Double,
    ): Double = a + b

    @LLMDescription("Subtracts the second number from the first and returns the difference.")
    @Tool
    fun minus(
        @LLMDescription("Minuend.") a: Double,
        @LLMDescription("Subtrahend.") b: Double,
    ): Double = a - b

    @LLMDescription("Multiplies two numbers and returns their product.")
    @Tool
    fun multiply(
        @LLMDescription("First factor.") a: Double,
        @LLMDescription("Second factor.") b: Double,
    ): Double = a * b

    @LLMDescription("Divides the first number by the second and returns the quotient. Fails on division by zero.")
    @Tool
    fun divide(
        @LLMDescription("Dividend.") a: Double,
        @LLMDescription("Divisor (must not be zero).") b: Double,
    ): Double {
        validate(abs(b) >= ZERO_DIVISOR_TOLERANCE) { DIVISION_BY_ZERO_ERROR }
        return a / b
    }
}
