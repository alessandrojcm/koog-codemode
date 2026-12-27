package dev.alessandrojcm.examples.support

import ai.koog.http.client.HttpClientFactoryResolver
import ai.koog.http.client.KoogHttpClient
import ai.koog.prompt.executor.clients.openai.OpenAIChatParams
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.executor.clients.openai.OpenAIResponsesParams
import ai.koog.prompt.executor.clients.openai.base.models.ReasoningEffort
import ai.koog.prompt.executor.clients.openai.models.ReasoningConfig
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * OpenCode Go, reached through its OpenAI-compatible endpoints, for the examples' live runs.
 *
 * Go serves most models on Chat Completions, but some responses omit `system_fingerprint`, which Koog's
 * `DeepSeekLLMClient` requires. Koog's [OpenAILLMClient] parses them, so models are declared under
 * [LLMProvider.OpenAI], with [LLMCapability.OpenAIEndpoint.Completions] or, for models Go serves only on the Responses
 * API, [LLMCapability.OpenAIEndpoint.Responses] to route their requests.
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
    private const val RESPONSES_PATH = "v1/responses"
    private const val USER_AGENT = "koog-codemode-examples/0.1.0"
    private const val SESSION_HEADER = "x-opencode-session"

    /** The environment variable that picks the model of every live run by its Go ID; see [live]. */
    const val MODEL_ENV = "OPENCODE_GO_MODEL"

    private val chatCompletions: LLMCapability = LLMCapability.OpenAIEndpoint.Completions
    private val responses: LLMCapability = LLMCapability.OpenAIEndpoint.Responses

    /**
     * Hy4 Flash, the cheapest paid model on Go with tool calling on Chat Completions. It accepts only reasoning effort
     * `none` or `high`, so live runs keep the model's default.
     */
    val hy4Flash: GoModel =
        GoModel(
            model("hy4-flash", chatCompletions, contextLength = 1_048_576, maxOutputTokens = 65_536),
            OpenAIChatParams(temperature = 0.0, parallelToolCalls = true),
            Price(inputUsdPerMillion = 0.07, outputUsdPerMillion = 0.281),
        )

    /**
     * DeepSeek V4.1 Flash, the cheapest DeepSeek model on Go with tool calling, at low reasoning effort: DeepSeek
     * reasons by default and reasoning tokens are billed as output. Its price is outside Go's peak-hour multiplier.
     */
    val deepSeekV41Flash: GoModel =
        GoModel(
            model("deepseek-v4.1-flash", chatCompletions, contextLength = 1_000_000, maxOutputTokens = 384_000),
            OpenAIChatParams(temperature = 0.0, parallelToolCalls = true, reasoningEffort = ReasoningEffort.LOW),
            Price(inputUsdPerMillion = 0.15, outputUsdPerMillion = 0.60),
        )

    /**
     * SubQ Savant 1.4 Free: free, and it doesn't train on requests, but Go serves it only on the Responses API, which
     * takes no temperature. Go lists only tool choice `auto` or `none` for it, and it may answer in text when a tool
     * call is required, so it is declared without tool choice: Koog's task subgraphs then ask it again to call a tool
     * instead of failing.
     */
    val subqSavantFree: GoModel =
        GoModel(
            model(
                "subq-savant-1.4-free",
                responses,
                contextLength = 4_194_304,
                maxOutputTokens = 131_072,
                toolChoice = false,
            ),
            OpenAIResponsesParams(parallelToolCalls = true, reasoning = ReasoningConfig(effort = ReasoningEffort.LOW)),
            Price(inputUsdPerMillion = 0.0, outputUsdPerMillion = 0.0),
        )

    /** The models [MODEL_ENV] can pick. */
    val models: List<GoModel> = listOf(hy4Flash, deepSeekV41Flash, subqSavantFree)

    /**
     * The model a live run uses: the one [MODEL_ENV] names, so every example can run on, say, a free model, or else
     * the example's [default].
     */
    fun live(default: GoModel): GoModel {
        val id = System.getenv(MODEL_ENV) ?: return default
        return models.find { it.model.id == id }
            ?: error("$MODEL_ENV=$id is not one of ${models.map { it.model.id }}.")
    }

    private fun model(
        id: String,
        endpoint: LLMCapability,
        contextLength: Long,
        maxOutputTokens: Long,
        toolChoice: Boolean = true,
    ): LLModel =
        LLModel(
            provider = LLMProvider.OpenAI,
            id = id,
            capabilities =
                listOfNotNull(
                    LLMCapability.Completion,
                    LLMCapability.Temperature.takeIf { endpoint == chatCompletions },
                    LLMCapability.Tools,
                    LLMCapability.ToolChoice.takeIf { toolChoice },
                    endpoint,
                ),
            contextLength = contextLength,
            maxOutputTokens = maxOutputTokens,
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
                settings =
                    OpenAIClientSettings(
                        baseUrl = BASE_URL,
                        chatCompletionsPath = CHAT_COMPLETIONS_PATH,
                        responsesAPIPath = RESPONSES_PATH,
                    ),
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
