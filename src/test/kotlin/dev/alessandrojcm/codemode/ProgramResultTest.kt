package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.core.dsl.extension.ReceivedToolResults
import ai.koog.agents.core.dsl.extension.nodeExecuteTools
import ai.koog.agents.core.dsl.extension.nodeLLMRequest
import ai.koog.agents.core.dsl.extension.nodeLLMSendToolResults
import ai.koog.agents.core.dsl.extension.onTextMessage
import ai.koog.agents.core.dsl.extension.onToolCalls
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.agents.features.eventHandler.feature.handleEvents
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.InMemoryPersistenceStorageProvider
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.MessagePart
import ai.koog.utils.io.use
import dev.alessandrojcm.codemode.durable.DurableCodeMode
import dev.alessandrojcm.codemode.durable.DurableProgramRun
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.ProgramRunReport
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import dev.alessandrojcm.codemode.durable.programHash
import dev.alessandrojcm.codemode.testing.mockLLMProgram
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private const val QUESTION = "Run it"
private const val SESSION = "session-1"
private const val CALL_ID = "call-1"

private val model =
    LLModel(
        provider = LLMProvider.OpenAI,
        id = "mock",
        capabilities = listOf(LLMCapability.Completion, LLMCapability.Tools),
        contextLength = 100_000,
    )

@Serializable
private data class Count(
    val n: Int,
)

private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

/** What one agent run showed of its `run_code` call. */
private class Observed {
    /** What the LLM read back. */
    val sent = ConcurrentLinkedQueue<MessagePart.Tool.Result>()

    /** The `run_code` results the strategy read from the node's output. */
    val read = ConcurrentLinkedQueue<ProgramResult>()
    val completed = ConcurrentLinkedQueue<ProgramResult>()
    val failed = ConcurrentLinkedQueue<Throwable?>()
    val reports = ConcurrentLinkedQueue<ProgramRunReport>()

    val text: String
        get() =
            sent
                .single()
                .parts
                .filterIsInstance<MessagePart.Text>()
                .joinToString("") { it.text }
}

/** Code mode's loop, with a node between the execution and the LLM that reads the results as a strategy would. */
private fun readingStrategy(observed: Observed) =
    strategy<String, String>("code-mode") {
        val callLLM by nodeLLMRequest()
        val executeTools by nodeExecuteTools(parallel = true)
        val readResults by node<ReceivedToolResults, ReceivedToolResults> { results ->
            observed.read += results.programResults()
            results
        }
        val sendToolResults by nodeLLMSendToolResults()
        edge(nodeStart forwardTo callLLM)
        edge(callLLM forwardTo executeTools onToolCalls { true })
        edge(callLLM forwardTo nodeFinish onTextMessage { true })
        edge(executeTools forwardTo readResults)
        edge(readResults forwardTo sendToolResults)
        edge(sendToolResults forwardTo executeTools onToolCalls { true })
        edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
    }

/**
 * Runs an agent whose LLM calls `run_code` once with [program], under [limits], then answers. A node between the
 * execution and the LLM reads the results as a strategy would. With [durable], [DurableCodeMode] is installed with it.
 */
private suspend fun observe(
    program: String,
    limits: CodeModeLimits = CodeModeLimits(),
    durable: (DurableCodeMode.Config.() -> Unit)? = null,
): Observed {
    val observed = Observed()
    val codeMode = CodeModeTool(Arithmetic().asTools(), limits)
    val executor =
        getMockExecutor {
            mockLLMProgram(program, CALL_ID) onRequestEquals QUESTION
            mockLLMAnswer("done").asDefaultResponse
        }
    val agent: GraphAIAgent<String, String> =
        AIAgent(
            promptExecutor = executor,
            agentConfig = AIAgentConfig(prompt("test") {}, model, maxAgentIterations = 20),
            strategy = readingStrategy(observed),
            toolRegistry =
                ToolRegistry {
                    tools(Arithmetic())
                    tool(codeMode)
                },
            installFeatures = {
                if (durable != null) {
                    install(Persistence) { storage = InMemoryPersistenceStorageProvider() }
                    install(DurableCodeMode) {
                        durable()
                        onProgramRun { observed.reports += it }
                    }
                }
                handleEvents {
                    onLLMCallStarting { event ->
                        observed.sent +=
                            event.prompt.messages
                                .flatMap { it.parts }
                                .filterIsInstance<MessagePart.Tool.Result>()
                    }
                    onToolCallCompleted { event ->
                        if (event.toolName == CodeModeTool.DEFAULT_NAME) {
                            observed.completed += ProgramResult.of(checkNotNull(event.toolResult))
                        }
                    }
                    onToolCallFailed { event ->
                        if (event.toolName == CodeModeTool.DEFAULT_NAME) observed.failed += event.error
                    }
                }
            },
        )
    assertEquals("done", agent.use { it.run(QUESTION, SESSION) })
    return observed
}

/** Checks that [observed] shows a `run_code` call that failed with [kind], as the LLM, Koog and a strategy see it. */
private fun assertFailed(
    observed: Observed,
    kind: ProgramFailureKind,
): ProgramResult.Failure {
    val sent = observed.sent.single()
    assertTrue(sent.isError, "the LLM reads a failed program as an error")
    val failure = assertIs<ProgramResult.Failure>(observed.read.single())
    assertEquals(kind, failure.kind)
    assertTrue(failure.render() in observed.text, "the LLM reads the program's own text, in Koog's message")
    assertTrue(failure.render().startsWith("$kind: "), failure.render())
    assertEquals(failure, assertIs<ProgramFailureException>(observed.failed.single()).result)
    assertTrue(observed.completed.isEmpty(), "onToolCallCompleted does not fire for a failed program")
    return failure
}

class ProgramResultTest {
    @Test
    fun `a program that fails to parse is a failed tool call`() =
        runTest {
            val failure = assertFailed(observe("return ("), ProgramFailureKind.PARSE_ERROR)

            assertNull(failure.limit)
        }

    @Test
    fun `a program that throws is a failed tool call, and the LLM still reads what it logged`() =
        runTest {
            val observed = observe("console.log('about to fail'); throw new Error('boom')")

            val failure = assertFailed(observed, ProgramFailureKind.EXECUTION_FAILURE)
            assertEquals(listOf("about to fail"), failure.logs)
            assertTrue(failure.message.startsWith("Error: boom"), failure.message)
            val logged =
                """


                console output:
                about to fail
                """.trimIndent()
            assertTrue(logged in observed.text, observed.text)
        }

    @Test
    fun `a program that times out is a failed tool call naming the limit`() =
        runTest {
            val observed = observe("while (true) {}", CodeModeLimits(timeout = 200.milliseconds))

            val failure = assertFailed(observed, ProgramFailureKind.TIMEOUT_EXCEEDED)
            assertEquals("timeout = 200ms, wall-clock time with tool waits included", failure.limit)
            assertTrue("\nLimit: ${checkNotNull(failure.limit)}." in observed.text, observed.text)
        }

    @Test
    fun `a program over maxToolCalls is a failed tool call naming the limit`() =
        runTest {
            val program = "await tools.plus({ a: 1, b: 1 })\nawait tools.plus({ a: 2, b: 2 })\nreturn 1"
            val observed = observe(program, CodeModeLimits(maxToolCalls = 1))

            val failure = assertFailed(observed, ProgramFailureKind.TOOL_CALL_LIMIT_EXCEEDED)
            assertEquals("maxToolCalls = 1 per program", failure.limit)
        }

    @Test
    fun `a failed program lists the calls that completed, failed ones included, and the LLM reads them`() =
        runTest {
            val program =
                """
                await tools.plus({ a: 1, b: 2 })
                try { await tools.divide({ a: 1, b: 0 }) } catch (e) {}
                console.log('nearly done')
                throw new Error('boom')
                """.trimIndent()
            val observed = observe(program)

            val failure = assertFailed(observed, ProgramFailureKind.EXECUTION_FAILURE)
            val (plus, divide) = failure.calls
            assertEquals(ProgramResult.Call("plus", Json.parseToJsonElement("""{"a":1,"b":2}"""), json("3.0")), plus)
            assertEquals("divide", divide.tool)
            assertNull(divide.result)
            assertTrue(checkNotNull(divide.error).contains("Division by zero"), divide.error)
            val listed =
                """
                2 tool calls completed before the failure, and their effects took place; reuse their results instead of calling again:
                tools.plus({"a":1,"b":2}) returned 3.0
                tools.divide({"a":1,"b":0}) threw: ${divide.error}

                console output:
                nearly done
                """.trimIndent()
            assertTrue(listed in observed.text, observed.text)
        }

    @Test
    fun `the calls a failed program lists are cut to a size the LLM can read`() {
        val calls =
            List(200) { i ->
                ProgramResult.Call("fetch", json("""{"page":$i}"""), result = JsonPrimitive("x".repeat(i * 10)))
            }
        val text = ProgramResult.Failure(ProgramFailureKind.EXECUTION_FAILURE, "Error: boom", calls = calls).render()

        val lines = text.lines()
        assertTrue(lines[2].startsWith("200 tool calls completed"), lines[2])
        val omitted = checkNotNull(Regex("""\((\d+) earlier not shown\)""").find(lines[2])).groupValues[1].toInt()
        val shown = lines.drop(3)
        assertEquals(200 - omitted, shown.size)
        val latest = """tools.fetch({"page":199}) returned "xxx"""
        assertTrue(shown.last().startsWith(latest), "the latest call is shown")
        assertTrue(shown.all { it.length <= ProgramResult.MAX_RENDERED_CALL_CHARS }, "each call is cut")
        assertTrue(shown.last().endsWith("…"))
        assertTrue(shown.sumOf { it.length + 1 } <= ProgramResult.MAX_RENDERED_CALLS_CHARS + 1, "${text.length}")
    }

    @Test
    fun `a program's value reaches the strategy as JSON though it logged, and the LLM reads what it did before`() =
        runTest {
            val observed = observe("console.log('checked', 3); return { n: 3 }")

            val sent = observed.sent.single()
            assertFalse(sent.isError)
            assertEquals(
                """
                {"n":3}

                console output:
                checked 3
                """.trimIndent(),
                observed.text,
            )
            val result = observed.read.single()
            assertEquals(ProgramResult.Success(Json.parseToJsonElement("""{"n":3}"""), listOf("checked 3")), result)
            assertEquals(Count(3), result.decodeValue<Count>())
            assertEquals(listOf(result), observed.completed.toList(), "onToolCallCompleted carries the result")
            assertTrue(observed.failed.isEmpty())
        }

    @Test
    fun `in durable mode a failed program is a failed tool call that doesn't stop the agent run, and is recorded`() =
        runTest {
            val journal = InMemoryJournalStore()
            val observed =
                observe("throw new Error('boom')", durable = { this.journal = journal })

            val failure = assertFailed(observed, ProgramFailureKind.EXECUTION_FAILURE)
            assertNull(observed.reports.single().failure, "a failed program doesn't stop the agent run")
            val output = checkNotNull(journal.read("$SESSION:$CALL_ID")?.programResultJson)
            assertEquals(failure, programResultJson.decodeFromString(ProgramResult.serializer(), output))
        }

    @Test
    fun `a durable run that failed fails again with its recorded result, without running`() =
        runTest {
            val store = InMemoryJournalStore()
            val environment = RecordingEnvironment(Arithmetic())
            val codeMode = CodeModeTool(Arithmetic().asTools())
            val program = CodeModeTool.Args("await tools.plus({ a: 1, b: 2 })\nthrow new Error('boom')")

            suspend fun attempt(): ProgramFailureException =
                withContext(DurableProgramRun(store, "run")) {
                    assertFailsWith<ProgramFailureException> { codeMode.run(program.code, environment) }
                }

            val first = attempt()
            val second = attempt()

            assertEquals(first.result, second.result)
            assertEquals(1, environment.calls.size, "the second attempt returned the recorded result")
            assertEquals(listOf("plus"), second.result.calls.map { it.tool }, "with the calls it recorded")
        }

    @Test
    fun `a durable run that failed after a replay lists its replayed calls with its live ones`() =
        runTest {
            val store = InMemoryJournalStore()
            val environment = RecordingEnvironment(Arithmetic())
            val tools = Arithmetic().asTools()
            val program = "await tools.plus({ a: 1, b: 2 })\nawait tools.plus({ a: 2, b: 2 })\nthrow new Error('boom')"
            // The journal of an execution that died after the first call.
            val header =
                JournalHeader(
                    "run",
                    programHash(program, tools.map { it.descriptor }),
                    randomSeed = 1,
                    startedAt = Instant.fromEpochMilliseconds(0),
                )
            val epoch = store.claim(header, epoch = null).epoch
            store
                .recordCall(
                    "run",
                    epoch,
                    RecordedCall(0, 0, "plus", """{"a":1,"b":2}""", RecordedResult.Returned("3.0")),
                )

            val failure =
                withContext(DurableProgramRun(store, "run")) {
                    assertFailsWith<ProgramFailureException> { CodeModeTool(tools).run(program, environment) }
                }.result

            assertEquals(1, environment.calls.size, "only the second call ran")
            assertEquals(listOf(json("3.0"), json("4.0")), failure.calls.map { it.result })
        }

    @Test
    fun `decoding a program's value`() {
        val success = ProgramResult.Success(Json.parseToJsonElement("""{"n":3}"""))
        val failure = ProgramResult.Failure(ProgramFailureKind.EXECUTION_FAILURE, "Error: boom")

        assertEquals(Count(3), success.decodeValue<Count>())
        assertEquals(Count(3), success.decodeValueOrNull<Count>())
        assertNull(success.decodeValueOrNull<List<Int>>(), "a value of another shape")
        assertNull(failure.decodeValueOrNull<Count>())
        assertEquals(failure, assertFailsWith<ProgramFailureException> { failure.decodeValue<Count>() }.result)
    }
}
