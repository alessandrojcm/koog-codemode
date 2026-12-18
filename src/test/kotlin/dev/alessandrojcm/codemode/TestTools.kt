package dev.alessandrojcm.codemode

import ai.koog.agents.core.environment.AIAgentEnvironment
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.agents.core.tools.annotations.Tool
import ai.koog.agents.core.tools.reflect.ToolSet
import ai.koog.agents.core.tools.validate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/** Leaf tools returning numbers, with a validation failure on division by zero. */
@LLMDescription("Arithmetic")
class Arithmetic : ToolSet {
    @LLMDescription("Adds two numbers.")
    @Tool
    fun plus(
        @LLMDescription("First addend.") a: Double,
        @LLMDescription("Second addend.") b: Double,
    ): Double = a + b

    @LLMDescription("Subtracts the second number from the first.")
    @Tool
    fun minus(
        a: Double,
        b: Double,
    ): Double = a - b

    @LLMDescription("Multiplies two numbers.")
    @Tool
    fun multiply(
        a: Double,
        b: Double,
    ): Double = a * b

    @LLMDescription("Divides the first number by the second. Fails on division by zero.")
    @Tool
    fun divide(
        a: Double,
        b: Double,
    ): Double {
        validate(b != 0.0) { "Division by zero" }
        return a / b
    }
}

/** Reports which coroutine its calls run in, and has a call that waits until it is cancelled. */
@LLMDescription("Probes for where code mode runs tool calls")
class ScopeProbe : ToolSet {
    val hangStarted = CompletableDeferred<Unit>()
    val hangCancelled = CompletableDeferred<Unit>()

    @LLMDescription("Returns the name of the coroutine the call runs in.")
    @Tool
    suspend fun coroutineName(): String = currentCoroutineContext()[CoroutineName]?.name.orEmpty()

    @LLMDescription("Waits until cancelled.")
    @Tool
    suspend fun hang(): String {
        hangStarted.complete(Unit)
        try {
            awaitCancellation()
        } finally {
            hangCancelled.complete(Unit)
        }
    }
}

/**
 * A tool that takes real time, as a slow API or a person answering does, and counts how many of its calls overlap. It
 * waits on [waitOn], off the test dispatcher, whose virtual time would skip the wait.
 */
@LLMDescription("A slow tool")
class Sleeper(
    private val waitOn: CoroutineDispatcher = Dispatchers.Default,
) : ToolSet {
    private val running = AtomicInteger()
    val maxRunning = AtomicInteger()
    val calls = AtomicInteger()

    @LLMDescription("Waits ms milliseconds of real time, then returns ms.")
    @Tool
    suspend fun nap(ms: Int): Int {
        val _ = calls.incrementAndGet()
        val _ = maxRunning.accumulateAndGet(running.incrementAndGet(), ::maxOf)
        try {
            withContext(waitOn) { delay(ms.toLong()) }
        } finally {
            val _ = running.decrementAndGet()
        }
        return ms
    }
}

/**
 * Runs [program] as Koog would, its calls going through [environment], durably if a `DurableProgramRun` is in the
 * coroutine context, and returns its [ProgramResult], failed or not: [CodeModeTool.execute] throws a failed program's
 * result as a [ProgramFailureException].
 */
internal suspend fun CodeModeTool.runForResult(
    program: String,
    environment: AIAgentEnvironment,
): ProgramResult =
    try {
        run(program, environment)
    } catch (failure: ProgramFailureException) {
        failure.result
    }
