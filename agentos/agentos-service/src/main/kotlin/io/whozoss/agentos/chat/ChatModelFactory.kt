package io.whozoss.agentos.chat

import com.google.genai.Client
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import mu.KLogging
import okhttp3.Interceptor
import org.springframework.ai.anthropic.AnthropicCacheOptions
import org.springframework.ai.anthropic.AnthropicCacheStrategy
import org.springframework.ai.anthropic.AnthropicCacheTtl
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.anthropic.http.okhttp.AnthropicHttpClientBuilderCustomizer
import org.springframework.ai.chat.messages.MessageType
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatOptions
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.ollama.OllamaChatModel
import org.springframework.ai.ollama.api.OllamaApi
import org.springframework.ai.ollama.api.OllamaChatOptions
import org.springframework.ai.ollama.management.ModelManagementOptions
import org.springframework.ai.ollama.management.PullModelStrategy
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import org.springframework.ai.retry.RetryUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import org.springframework.stereotype.Component
import java.net.URI

/**
 * Configuration for Anthropic-specific features.
 *
 * [promptCachingEnabled] activates the `CONVERSATION_HISTORY` caching strategy on every
 * Anthropic chat model instance created by [ChatModelFactory]. When enabled, Anthropic
 * caches the system prompt, tool definitions, and the growing conversation history across
 * API calls. This is the optimal strategy for agent runs: each turn reuses the cached
 * prefix built by previous turns, yielding significant cost and latency savings on
 * multi-turn interactions.
 *
 * Default: `true`. Disable via `agentos.anthropic.prompt-caching-enabled=false` or
 * `AGENTOS_ANTHROPIC_PROMPT_CACHING_ENABLED=false`.
 */
@ConfigurationProperties(prefix = "agentos.anthropic")
data class AnthropicProperties(
    @DefaultValue("true")
    val promptCachingEnabled: Boolean,
)

/**
 * Builds the provider-specific [ChatModel] for an [AiApiType]. A model of an [AiApiType.OpenAI] provider is called
 * through the API its [ModelApi] says, or the one [autoApi] picks; the other types have one API each. The headers saved
 * on the provider go with every call, except to Gemini and Ollama.
 *
 * Spring AI 2 chat models never execute tools (checked in the 2.0.2 sources of the OpenAI, Anthropic, Google GenAI
 * and Ollama models): they only read the tool definitions of the request and return the tool calls. Tools run in
 * [UsageTrackingChatModel] or in the `ChatClient` advisor, both through [io.whozoss.agentos.agent.RoundAwareToolCallingManager]
 * (see [ChatClientProvider]). So no tool calling manager is given to the OpenAI and Anthropic builders (the setter is
 * deprecated for removal), and Gemini and Ollama, whose constructors require one, get [DEFINITIONS_ONLY].
 * The Messages API is the exception, see [MessagesBody].
 *
 * [requestyPromptCache] tells which models get the explicit prompt cache markers through Requesty; every model
 * reached through Requesty also gets the case id, the tool tags and `extra.TOOL` metadata of [RequestyMetadata].
 * [isRequestyBaseUrl] tells whether a base URL is the Requesty router. Spring always uses the public constructor,
 * which matches on the host ([RequestyPromptCache.isRequesty]); the internal one lets the wire tests stand a
 * loopback stub in for Requesty.
 */
@Component
class ChatModelFactory internal constructor(
    private val observationRegistry: ObservationRegistry,
    private val anthropicProperties: AnthropicProperties,
    private val usageConfig: UsageConfigProperties,
    private val requestyPromptCache: RequestyPromptCacheProperties = RequestyPromptCacheProperties(),
    private val aiProviderProperties: AiProviderProperties = AiProviderProperties(),
    private val isRequestyBaseUrl: (String) -> Boolean,
) {
    @Autowired
    constructor(
        observationRegistry: ObservationRegistry,
        anthropicProperties: AnthropicProperties,
        usageConfig: UsageConfigProperties = UsageConfigProperties(),
        requestyPromptCache: RequestyPromptCacheProperties = RequestyPromptCacheProperties(),
        aiProviderProperties: AiProviderProperties = AiProviderProperties(),
    ) : this(
        observationRegistry,
        anthropicProperties,
        usageConfig,
        requestyPromptCache,
        aiProviderProperties,
        RequestyPromptCache::isRequesty,
    )

    private val refusedReasoning = RefusedReasoning()

    fun createChatModel(
        apiType: AiApiType,
        baseUrl: String?,
        apiKey: String?,
        modelName: String,
        temperature: Double? = null,
        /** Maximum tokens to generate in the completion. Does not affect the input context window. */
        maxCompletionTokens: Int? = null,
        headers: Map<String, String> = emptyMap(),
        /** Null keeps the provider default; ignored for Anthropic and Gemini, where it is rejected at save time. */
        reasoningEffort: ReasoningEffort? = null,
        /** The calling user's choice; EXTENDED only changes the request for Claude models via Requesty. */
        promptCacheTtl: PromptCacheTtl = PromptCacheTtl.STANDARD,
        /** Receives the cost reported in OpenAI-compatible responses (e.g. Requesty `usage.cost`). */
        providerCost: ProviderReportedCost? = null,
        /** Id of the case of the requests; only Requesty requests carry it (as metadata). */
        caseId: String? = null,
        /** The model's choice for an [AiApiType.OpenAI] provider; null picks one with [autoApi]. */
        api: ModelApi? = null,
    ): ChatModel {
        val resolvedApiKey = apiKey ?: ""
        return when (apiType) {
            AiApiType.OpenAI -> {
                val url = baseUrl ?: OPENAI_DEFAULT_BASE_URL
                val resolvedApi = api ?: autoApi(url, modelName)
                logger.info { "Model $modelName is called through $resolvedApi (${if (api == null) "auto" else "set on the model"})" }
                when (resolvedApi) {
                    ModelApi.RESPONSES -> {
                        createResponsesModel(
                            baseUrl = url,
                            apiKey = resolvedApiKey,
                            model = modelName,
                            temperature = temperature,
                            maxCompletionTokens = maxCompletionTokens,
                            headers = headers,
                            reasoningEffort = reasoningEffort,
                            providerCost = providerCost,
                            caseId = caseId,
                        )
                    }

                    ModelApi.MESSAGES -> {
                        createMessagesModel(
                            baseUrl = url,
                            apiKey = resolvedApiKey,
                            model = modelName,
                            maxCompletionTokens = maxCompletionTokens,
                            headers = headers,
                            reasoningEffort = reasoningEffort,
                            promptCacheTtl = promptCacheTtl,
                            providerCost = providerCost,
                            caseId = caseId,
                        )
                    }

                    ModelApi.CHAT_COMPLETIONS -> {
                        createChatCompletionsModel(
                            baseUrl = url,
                            apiKey = resolvedApiKey,
                            model = modelName,
                            temp = temperature ?: DEFAULT_TEMPERATURE,
                            maxCompletionTokens = maxCompletionTokens,
                            headers = headers,
                            reasoningEffort = reasoningEffort,
                            promptCacheTtl = promptCacheTtl,
                            providerCost = providerCost,
                            caseId = caseId,
                        )
                    }
                }
            }

            AiApiType.vLLM -> {
                createVllmModel(
                    baseUrl = baseUrl!!,
                    apiKey = resolvedApiKey,
                    model = modelName,
                    temp = temperature ?: DEFAULT_TEMPERATURE,
                    maxCompletionTokens = maxCompletionTokens,
                    headers = headers,
                    reasoningEffort = reasoningEffort,
                )
            }

            AiApiType.Anthropic -> {
                createAnthropicModel(
                    baseUrl = baseUrl ?: ANTHROPIC_DEFAULT_BASE_URL,
                    apiKey = resolvedApiKey,
                    model = modelName,
                    temp = temperature ?: DEFAULT_TEMPERATURE,
                    maxCompletionTokens = maxCompletionTokens,
                    headers = headers,
                )
            }

            AiApiType.Gemini -> {
                createGeminiModel(
                    apiKey = resolvedApiKey,
                    model = modelName,
                    temp = temperature ?: DEFAULT_TEMPERATURE,
                    maxCompletionTokens = maxCompletionTokens,
                )
            }

            AiApiType.Ollama -> {
                createOllamaModel(
                    baseUrl = baseUrl ?: OLLAMA_DEFAULT_BASE_URL,
                    model = modelName,
                    temp = temperature ?: DEFAULT_TEMPERATURE,
                    maxCompletionTokens = maxCompletionTokens,
                    reasoningEffort = reasoningEffort,
                )
            }
        }
    }

    /**
     * The API of a model set to Auto. Only OpenAI and Requesty are known to have the Responses API; any other host gets
     * chat completions, which nearly all of them have. Claude via Requesty gets its own API, the one that takes back its
     * thinking and its cache markers.
     */
    internal fun autoApi(
        baseUrl: String,
        model: String,
    ): ModelApi {
        val requesty = isRequestyBaseUrl(baseUrl)
        return when {
            requesty && requestyPromptCache.matchesModel(model) -> ModelApi.MESSAGES
            requesty || isOpenAi(baseUrl) -> ModelApi.RESPONSES
            else -> ModelApi.CHAT_COMPLETIONS
        }
    }

    /** The Responses API. The temperature is sent only when configured: reasoning models may refuse it. */
    private fun createResponsesModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        temperature: Double?,
        maxCompletionTokens: Int?,
        headers: Map<String, String>,
        reasoningEffort: ReasoningEffort?,
        providerCost: ProviderReportedCost?,
        caseId: String?,
    ): ChatModel {
        val options =
            OpenAiResponsesChatOptions
                .builder()
                .baseUrl(toOpenAiSdkBaseUrl(baseUrl))
                .apiKey(apiKey)
                .customHeaders(headers.savedOnProvider())
                .timeout(aiProviderProperties.requestTimeout)
                .model(model)
                .temperature(temperature)
                .maxOutputTokens(maxCompletionTokens)
                .reasoningEffort(reasoningEffort?.wireValue())
                .build()
        val http = InFlightCall()
        val model =
            OpenAiResponsesChatModel
                .builder()
                .options(options)
                .observationRegistry(observationRegistry)
                .httpClientBuilderCustomizers(
                    openAiHooks(
                        http,
                        ResponsesItems.withoutIds,
                        // The case id and the tools just called, as on chat completions; the cache markers are not for it.
                        RequestyRequestRewriter.okHttpInterceptor(listOf(RequestyMetadata.step(caseId))).takeIf { isRequestyBaseUrl(baseUrl) },
                        providerCost?.let(ProviderCostCapture::okHttpInterceptor),
                    ),
                ).build()
        return ReasoningFallbackChatModel(SdkChatModel(model, http, ModelApi.RESPONSES), refusedReasoning)
    }

    /**
     * Anthropic's Messages API. Spring AI sends no temperature to it. It puts cache markers on the last tool, the
     * system prompt, the last user message and the last tool result: four, which is all Anthropic takes.
     */
    private fun createMessagesModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        maxCompletionTokens: Int?,
        headers: Map<String, String>,
        reasoningEffort: ReasoningEffort?,
        promptCacheTtl: PromptCacheTtl,
        providerCost: ProviderReportedCost?,
        caseId: String?,
    ): ChatModel {
        val ttl = if (promptCacheTtl == PromptCacheTtl.EXTENDED) AnthropicCacheTtl.ONE_HOUR else AnthropicCacheTtl.FIVE_MINUTES
        val options =
            AnthropicChatOptions
                .builder()
                // The SDK adds /v1/messages itself.
                .baseUrl(baseUrl.trimEnd('/').removeSuffix("/v1"))
                .apiKey(apiKey)
                // Requesty may send the call to Vertex, which refuses the newer version the SDK asks for.
                .customHeaders(mapOf("anthropic-version" to "2023-06-01") + headers.savedOnProvider())
                .timeout(aiProviderProperties.requestTimeout)
                .model(model)
                .maxTokens(maxCompletionTokens ?: MESSAGES_DEFAULT_MAX_TOKENS)
                // As Spring AI does for OpenAI's SDK.
                .maxRetries(3)
                .cacheOptions(
                    AnthropicCacheOptions
                        .builder()
                        .strategy(AnthropicCacheStrategy.CONVERSATION_HISTORY)
                        .cacheToolResults(true)
                        .messageTypeTtl(MessageType.entries.associateWith { ttl })
                        .build(),
                ).applyReasoningEffort(reasoningEffort)
                .build()
        val http = InFlightCall()
        val messagesBody = MessagesBody(requesty = isRequestyBaseUrl(baseUrl))
        val hooks =
            listOfNotNull(
                http,
                messagesBody,
                RequestyRequestRewriter.okHttpInterceptor(listOf(RequestyMetadata.step(caseId))).takeIf { isRequestyBaseUrl(baseUrl) },
                providerCost?.let(ProviderCostCapture::okHttpInterceptor),
            )
        val chatModel =
            AnthropicChatModel
                .builder()
                .options(options)
                .toolCallingManager(messagesBody)
                .observationRegistry(observationRegistry)
                .httpClientBuilderCustomizers(hooks.map { hook -> AnthropicHttpClientBuilderCustomizer { it.interceptor(hook) } })
                .build()
        return ReasoningFallbackChatModel(SdkChatModel(chatModel, http, ModelApi.MESSAGES), refusedReasoning)
    }

    /** OkHttp interceptors for the transport of the OpenAI SDK behind Spring AI 2, in this order. */
    private fun openAiHooks(vararg hooks: Interceptor?): List<OpenAiHttpClientBuilderCustomizer> =
        hooks.filterNotNull().map { hook -> OpenAiHttpClientBuilderCustomizer { it.interceptor(hook) } }

    /** The headers saved on the provider, without any that would replace the key or the API version. The case id goes to vLLM only. */
    private fun Map<String, String>.savedOnProvider() = filterKeys { it.lowercase() !in NOT_SAVED_HEADERS }

    private fun createChatCompletionsModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        temp: Double,
        maxCompletionTokens: Int?,
        headers: Map<String, String>,
        reasoningEffort: ReasoningEffort?,
        promptCacheTtl: PromptCacheTtl,
        providerCost: ProviderReportedCost?,
        caseId: String?,
    ): ChatModel {
        val requestySteps =
            requestyBodySteps(baseUrl = baseUrl, model = model, promptCacheTtl = promptCacheTtl, caseId = caseId)
        val optionsBuilder =
            OpenAiChatOptions
                .builder()
                .baseUrl(toOpenAiSdkBaseUrl(baseUrl))
                .apiKey(apiKey)
                .customHeaders(headers.savedOnProvider())
                .timeout(aiProviderProperties.requestTimeout)
                .temperature(temp)
                .model(model)
        if (usageConfig.enabled) {
            optionsBuilder.streamUsage(true)
        }
        if (maxCompletionTokens != null) {
            optionsBuilder.maxCompletionTokens(maxCompletionTokens)
        }
        val options = optionsBuilder.applyReasoningEffort(reasoningEffort).build()

        val http = InFlightCall()
        val chatModel =
            OpenAiChatModel
                .builder()
                .options(options)
                .observationRegistry(observationRegistry)
                .httpClientBuilderCustomizers(
                    openAiHooks(
                        http,
                        requestySteps.takeIf { it.isNotEmpty() }?.let(RequestyRequestRewriter::okHttpInterceptor),
                        providerCost?.let(ProviderCostCapture::okHttpInterceptor),
                    ),
                ).build()
        return SdkChatModel(chatModel, http, ModelApi.CHAT_COMPLETIONS)
    }

    /**
     * The edits of the request body for [baseUrl], [model] and [caseId]: none outside Requesty; through Requesty the
     * request metadata always ([RequestyMetadata]: the case id and the tools just called, as `extra.TOOL` and as tags,
     * which the Requesty dashboard groups and filters by), preceded by the explicit cache markers when the model matches
     * [RequestyPromptCacheProperties.modelPattern]. The cache step runs first, so the metadata is merged into the
     * `requesty` object it prepared.
     */
    private fun requestyBodySteps(
        baseUrl: String,
        model: String,
        promptCacheTtl: PromptCacheTtl,
        caseId: String?,
    ): List<RequestyBodyStep> =
        when {
            !isRequestyBaseUrl(baseUrl) -> {
                emptyList()
            }

            requestyPromptCache.matchesModel(model) -> {
                listOf(RequestyPromptCache.step(ttl = promptCacheTtl), RequestyMetadata.step(caseId = caseId))
            }

            else -> {
                listOf(RequestyMetadata.step(caseId = caseId))
            }
        }

    private fun createVllmModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        temp: Double,
        maxCompletionTokens: Int?,
        headers: Map<String, String>,
        reasoningEffort: ReasoningEffort?,
    ): ChatModel {
        val optionsBuilder =
            OpenAiChatOptions
                .builder()
                .baseUrl(toOpenAiSdkBaseUrl(baseUrl))
                .apiKey(apiKey)
                .timeout(aiProviderProperties.requestTimeout)
                .temperature(temp)
                .model(model)
        if (headers.isNotEmpty()) {
            optionsBuilder.customHeaders(headers)
        }
        if (usageConfig.enabled) {
            optionsBuilder.streamUsage(true)
        }
        if (maxCompletionTokens != null) {
            optionsBuilder.maxTokens(maxCompletionTokens)
        }
        val options = optionsBuilder.applyVllmReasoningEffort(reasoningEffort).build()

        val http = InFlightCall()
        val chatModel =
            OpenAiChatModel
                .builder()
                .options(options)
                .observationRegistry(observationRegistry)
                .httpClientBuilderCustomizers(openAiHooks(http))
                .build()
        return SdkChatModel(chatModel, http)
    }

    private fun createAnthropicModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        temp: Double,
        maxCompletionTokens: Int?,
        headers: Map<String, String>,
    ): ChatModel {
        val options =
            AnthropicChatOptions
                .builder()
                // The SDK adds /v1/messages itself.
                .baseUrl(baseUrl.trimEnd('/').removeSuffix("/v1"))
                .apiKey(apiKey)
                .customHeaders(headers.savedOnProvider())
                .timeout(aiProviderProperties.requestTimeout)
                .temperature(temp)
                .model(model)

        if (maxCompletionTokens != null) {
            options.maxTokens(maxCompletionTokens)
        }

        if (anthropicProperties.promptCachingEnabled) {
            options.cacheOptions(
                AnthropicCacheOptions
                    .builder()
                    .strategy(AnthropicCacheStrategy.CONVERSATION_HISTORY)
                    .build(),
            )
        }

        val http = InFlightCall()
        val chatModel =
            AnthropicChatModel
                .builder()
                .options(options.build())
                .observationRegistry(observationRegistry)
                .httpClientBuilderCustomizer { it.interceptor(http) }
                .build()
        return ReasoningFallbackChatModel(SdkChatModel(chatModel, http), refusedReasoning)
    }

    private fun createGeminiModel(
        apiKey: String,
        model: String,
        temp: Double,
        maxCompletionTokens: Int?,
    ): ChatModel {
        val api = Client.builder().apiKey(apiKey).build()

        val optionsBuilder =
            GoogleGenAiChatOptions
                .builder()
                .model(model)
                .temperature(temp)
        if (maxCompletionTokens != null) {
            optionsBuilder.maxOutputTokens(maxCompletionTokens)
        }
        val options = optionsBuilder.build()

        return GoogleGenAiChatModel(
            api,
            options,
            DEFINITIONS_ONLY,
            RetryUtils.DEFAULT_RETRY_TEMPLATE,
            observationRegistry,
        )
    }

    private fun createOllamaModel(
        baseUrl: String,
        model: String,
        temp: Double,
        maxCompletionTokens: Int?,
        reasoningEffort: ReasoningEffort?,
    ): ChatModel {
        val api = OllamaApi.builder().baseUrl(baseUrl).build()

        val optionsBuilder =
            OllamaChatOptions
                .builder()
                .model(model)
                .temperature(temp)
        if (maxCompletionTokens != null) {
            optionsBuilder.numPredict(maxCompletionTokens)
        }
        val options = optionsBuilder.applyReasoningEffort(reasoningEffort).build()

        return OllamaChatModel(
            api,
            options,
            DEFINITIONS_ONLY,
            observationRegistry,
            ModelManagementOptions
                .builder()
                .pullModelStrategy(PullModelStrategy.NEVER)
                .build(),
        )
    }

    companion object : KLogging() {
        /** Whether [baseUrl] is OpenAI itself (`api.openai.com` or a regional subdomain). */
        private fun isOpenAi(baseUrl: String): Boolean {
            val host = runCatching { URI(baseUrl.trim()).host }.getOrNull()?.lowercase() ?: return false
            return host == OPENAI_HOST || host.endsWith(".$OPENAI_HOST")
        }

        /**
         * Spring AI 1.x appended `/v1/chat/completions` to the configured base URL; the official
         * OpenAI SDK used by Spring AI 2.x expects the base URL to already end with `/v1`.
         * Normalizing here keeps existing provider configurations (`https://api.openai.com`,
         * `http://vllm-host:8000`) working unchanged.
         */
        internal fun toOpenAiSdkBaseUrl(baseUrl: String): String {
            val trimmed = baseUrl.trimEnd('/')
            return if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
        }

        private const val DEFAULT_TEMPERATURE = 1.0
        private const val OPENAI_HOST = "api.openai.com"
        private val NOT_SAVED_HEADERS = setOf("authorization", "x-api-key", "anthropic-version", ChatClientProvider.X_SESSION_ID.lowercase())

        /** Requesty answers an empty content without a limit, and the default of Spring AI (4,096) cuts answers. */
        private const val MESSAGES_DEFAULT_MAX_TOKENS = 64_000

        /** Only used by Gemini and Ollama to read the tool definitions of a request: they never execute tools. */
        private val DEFINITIONS_ONLY: ToolCallingManager = ToolCallingManager.builder().build()
        private const val OPENAI_DEFAULT_BASE_URL = "https://api.openai.com"
        private const val ANTHROPIC_DEFAULT_BASE_URL = "https://api.anthropic.com"
        private const val OLLAMA_DEFAULT_BASE_URL = "http://localhost:11434"
    }
}
