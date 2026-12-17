package dev.alessandrojcm.examples.support

import ai.koog.http.client.HttpClientFactoryResolver
import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.executor.clients.openai.OpenAIChatParams
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * OpenCode Go, reached through its OpenAI Chat Completions endpoint, for the examples' live runs.
 *
 * Go serves its models on Chat Completions, but some responses omit `system_fingerprint`, which Koog's
 * `DeepSeekLLMClient` requires. Koog's [OpenAILLMClient] parses them, so models are declared under
 * [LLMProvider.OpenAI] with [LLMCapability.OpenAIEndpoint.Completions] to route requests to Chat Completions.
 *
 * List the models and their prices with `curl https://opencode.ai/inference/go/v1/models`. Live runs draw from a
 * shared allowance: keep them on the cheapest model with tool calling and few in number.
 *
 * See https://opencode.ai/docs/console/harnesses#base-urls and https://opencode.ai/docs/console/go/#endpoints.
 */
object OpenCodeGo {
    const val API_KEY_ENV = "OPENCODE_KEY"

    private const val BASE_URL = "https://opencode.ai/inference/go/openai"
    private const val CHAT_COMPLETIONS_PATH = "v1/chat/completions"
    private const val USER_AGENT = "koog-codemode-examples/0.1.0"
    private const val SESSION_HEADER = "x-opencode-session"

    /** A model Go serves on Chat Completions, with tool calling. */
    fun model(
        id: String,
        contextLength: Long,
        maxOutputTokens: Long,
    ): LLModel =
        LLModel(
            provider = LLMProvider.OpenAI,
            id = id,
            capabilities =
                listOf(
                    LLMCapability.Completion,
                    LLMCapability.Temperature,
                    LLMCapability.Tools,
                    LLMCapability.ToolChoice,
                    LLMCapability.OpenAIEndpoint.Completions,
                ),
            contextLength = contextLength,
            maxOutputTokens = maxOutputTokens,
        )

    /** The cheapest model on Go with tool calling on Chat Completions (USD 0.07 in, 0.281 out per million tokens). */
    val hy4Flash: LLModel = model("hy4-flash", contextLength = 1_048_576, maxOutputTokens = 65_536)

    /** The cheapest DeepSeek model on Go with tool calling, which the calculator example was measured with. */
    val deepSeekV41Flash: LLModel = model("deepseek-v4.1-flash", contextLength = 1_000_000, maxOutputTokens = 384_000)

    /**
     * Deterministic sampling, parallel tool calls, and low reasoning effort: DeepSeek reasons by default and
     * reasoning tokens are billed as output.
     */
    val params: LLMParams =
        OpenAIChatParams(
            temperature = 0.0,
            parallelToolCalls = true,
            reasoningEffort = ReasoningEffort.LOW,
        )

    /** Deterministic sampling and parallel tool calls, with the model's default reasoning, for models without `low`. */
    val defaultReasoningParams: LLMParams =
        OpenAIChatParams(
            temperature = 0.0,
            parallelToolCalls = true,
        )

    /** [API_KEY_ENV] from the environment, as `fnox exec` provides it, or an error saying how to set it. */
    fun apiKey(): String =
        System.getenv(API_KEY_ENV)
            ?: error("Set $API_KEY_ENV (run through a mise task, which loads it from the keychain with fnox).")

    /**
     * Builds an executor for Go. Go expects clients to identify themselves and to send one stable session ID per
     * conversation for routing and prompt caching, so every request carries both.
     */
    fun executor(
        apiKey: String,
        sessionId: String = "ses_${UUID.randomUUID()}",
    ): MultiLLMPromptExecutor {
        val client =
            OpenAILLMClient(
                apiKey = apiKey,
                settings = OpenAIClientSettings(baseUrl = BASE_URL, chatCompletionsPath = CHAT_COMPLETIONS_PATH),
                httpClientFactory =
                    HeaderInjectingHttpClientFactory(
                        extraHeaders = mapOf("User-Agent" to USER_AGENT, SESSION_HEADER to sessionId),
                    ),
            )
        return MultiLLMPromptExecutor(LLMProvider.OpenAI to client)
    }
}

/** Adds [extraHeaders] to every client created by [delegate], which defaults to Koog's discovered factory. */
internal class HeaderInjectingHttpClientFactory(
    private val extraHeaders: Map<String, String>,
    private val delegate: KoogHttpClient.Factory = HttpClientFactoryResolver.resolve(),
) : KoogHttpClient.Factory {
    override fun create(
        clientName: String,
        baseUrl: String,
        headers: Map<String, String>,
        queryParameters: Map<String, String>,
        requestTimeoutMillis: Long,
        connectTimeoutMillis: Long,
        socketTimeoutMillis: Long,
        json: Json,
    ): KoogHttpClient =
        delegate.create(
            clientName = clientName,
            baseUrl = baseUrl,
            headers = headers + extraHeaders,
            queryParameters = queryParameters,
            requestTimeoutMillis = requestTimeoutMillis,
            connectTimeoutMillis = connectTimeoutMillis,
            socketTimeoutMillis = socketTimeoutMillis,
            json = json,
        )
}
