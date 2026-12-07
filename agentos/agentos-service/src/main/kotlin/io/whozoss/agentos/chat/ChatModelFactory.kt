package io.whozoss.agentos.chat

import com.google.genai.Client
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.anthropic.api.AnthropicApi
import org.springframework.ai.anthropic.api.AnthropicCacheOptions
import org.springframework.ai.anthropic.api.AnthropicCacheStrategy
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatOptions
import org.springframework.ai.model.tool.DefaultToolCallingManager
import org.springframework.ai.model.tool.DefaultToolExecutionEligibilityPredicate
import org.springframework.ai.ollama.OllamaChatModel
import org.springframework.ai.ollama.api.OllamaApi
import org.springframework.ai.ollama.api.OllamaChatOptions
import org.springframework.ai.ollama.management.ModelManagementOptions
import org.springframework.ai.ollama.management.PullModelStrategy
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.api.OpenAiApi
import org.springframework.ai.retry.RetryUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import org.springframework.stereotype.Component
import org.springframework.util.LinkedMultiValueMap
import org.springframework.web.client.RestClient
import org.springframework.web.reactive.function.client.WebClient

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
 * Builds the provider-specific [ChatModel] for an [AiApiType].
 *
 * [requestyPromptCache] tells which models get the explicit prompt cache markers through Requesty.
 * [openAiResponses] tells which models of OpenAI and Requesty use the Responses API.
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
    private val openAiResponses: OpenAiResponsesProperties = OpenAiResponsesProperties(),
    private val isRequestyBaseUrl: (String) -> Boolean,
) {
    @Autowired
    constructor(
        observationRegistry: ObservationRegistry,
        anthropicProperties: AnthropicProperties,
        usageConfig: UsageConfigProperties = UsageConfigProperties(),
        requestyPromptCache: RequestyPromptCacheProperties = RequestyPromptCacheProperties(),
        openAiResponses: OpenAiResponsesProperties = OpenAiResponsesProperties(),
    ) : this(
        observationRegistry,
        anthropicProperties,
        usageConfig,
        requestyPromptCache,
        openAiResponses,
        RequestyPromptCache::isRequesty,
    )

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
    ): ChatModel {
        val resolvedApiKey = apiKey ?: ""
        return when (apiType) {
            AiApiType.OpenAI -> {
                val openAiBaseUrl = baseUrl ?: OPENAI_DEFAULT_BASE_URL
                if (usesResponsesApi(openAiBaseUrl, modelName, promptCacheTtl)) {
                    createOpenAiResponsesModel(
                        baseUrl = openAiBaseUrl,
                        apiKey = resolvedApiKey,
                        model = modelName,
                        temperature = temperature,
                        maxCompletionTokens = maxCompletionTokens,
                        headers = headers,
                        reasoningEffort = reasoningEffort,
                        providerCost = providerCost,
                    )
                } else {
                    createOpenAiModel(
                        baseUrl = openAiBaseUrl,
                        apiKey = resolvedApiKey,
                        model = modelName,
                        temp = temperature ?: DEFAULT_TEMPERATURE,
                        maxCompletionTokens = maxCompletionTokens,
                        reasoningEffort = reasoningEffort,
                        promptCacheTtl = promptCacheTtl,
                        providerCost = providerCost,
                    )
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
     * Whether a call goes to the Responses API. Only OpenAI and Requesty are known to have it: another OpenAI-compatible
     * server stays on chat completions. So does a Claude model via Requesty when the user chose the one-hour cache, as
     * Requesty only offers the 5-minute one on the Responses API.
     */
    private fun usesResponsesApi(
        baseUrl: String,
        model: String,
        promptCacheTtl: PromptCacheTtl,
    ): Boolean {
        val requesty = isRequestyBaseUrl(baseUrl)
        val needsOneHourCache =
            requesty && promptCacheTtl == PromptCacheTtl.EXTENDED && requestyPromptCache.matchesModel(model)
        return openAiResponses.covers(model) && (requesty || OpenAiResponsesChatModel.isOpenAi(baseUrl)) && !needsOneHourCache
    }

    /** Unlike chat completions, the temperature is sent only when configured: reasoning models may refuse it. */
    private fun createOpenAiResponsesModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        temperature: Double?,
        maxCompletionTokens: Int?,
        headers: Map<String, String>,
        reasoningEffort: ReasoningEffort?,
        providerCost: ProviderReportedCost?,
    ): ChatModel {
        val options = OpenAiChatOptions.builder().model(model)
        temperature?.let { options.temperature(it) }
        maxCompletionTokens?.let { options.maxCompletionTokens(it) }
        return OpenAiResponsesChatModel(
            baseUrl = baseUrl,
            apiKey = apiKey,
            headers = headers,
            defaultOptions = options.applyReasoningEffort(reasoningEffort).build(),
            autoCache = isRequestyBaseUrl(baseUrl) && requestyPromptCache.matchesModel(model),
            providerCost = providerCost,
            observationRegistry = observationRegistry,
        )
    }

    private fun createOpenAiModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        temp: Double,
        maxCompletionTokens: Int?,
        reasoningEffort: ReasoningEffort?,
        promptCacheTtl: PromptCacheTtl,
        providerCost: ProviderReportedCost? = null,
    ): ChatModel {
        // Same defaults as OpenAiApi.Builder; request/response hooks are added only when needed.
        val restClientBuilder = RestClient.builder()
        val webClientBuilder = WebClient.builder()
        if (providerCost != null) {
            // Reads the cost the provider reports in the response.
            restClientBuilder.requestInterceptor(ProviderCostCapture.interceptor(providerCost))
            webClientBuilder.filter(ProviderCostCapture.filter(providerCost))
        }
        if (isRequestyBaseUrl(baseUrl) && requestyPromptCache.matchesModel(model)) {
            // Rewrites the outgoing request body; independent of the response-side cost hooks above.
            restClientBuilder.requestInterceptor(RequestyPromptCache.interceptor(promptCacheTtl))
            webClientBuilder.filter(RequestyPromptCache.filter(promptCacheTtl))
        }
        val api =
            OpenAiApi
                .Builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey)
                .restClientBuilder(restClientBuilder)
                .webClientBuilder(webClientBuilder)
                .build()

        val optionsBuilder =
            OpenAiChatOptions
                .builder()
                .temperature(temp)
                .model(model)
        if (usageConfig.enabled) {
            optionsBuilder.streamUsage(true)
        }
        if (maxCompletionTokens != null) {
            optionsBuilder.maxCompletionTokens(maxCompletionTokens)
        }
        val options = optionsBuilder.applyReasoningEffort(reasoningEffort).build()

        return OpenAiChatModel(
            api,
            options,
            DefaultToolCallingManager.builder().build(),
            RetryUtils.DEFAULT_RETRY_TEMPLATE,
            observationRegistry,
            DefaultToolExecutionEligibilityPredicate(),
        )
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
        var builder = OpenAiApi.Builder().baseUrl(baseUrl).apiKey(apiKey)
        if (headers.isNotEmpty()) {
            val multiValueHeaders =
                LinkedMultiValueMap<String, String>(
                    headers.mapValues { (_, value) -> listOf(value) },
                )
            builder = builder.headers(multiValueHeaders)
        }
        val api = builder.build()

        val optionsBuilder =
            OpenAiChatOptions
                .builder()
                .temperature(temp)
                .model(model)
        if (usageConfig.enabled) {
            optionsBuilder.streamUsage(true)
        }
        if (maxCompletionTokens != null) {
            optionsBuilder.maxTokens(maxCompletionTokens)
        }
        val options = optionsBuilder.applyVllmReasoningEffort(reasoningEffort).build()

        return OpenAiChatModel(
            api,
            options,
            DefaultToolCallingManager.builder().build(),
            RetryUtils.DEFAULT_RETRY_TEMPLATE,
            observationRegistry,
            DefaultToolExecutionEligibilityPredicate(),
        )
    }

    private fun createAnthropicModel(
        baseUrl: String,
        apiKey: String,
        model: String,
        temp: Double,
        maxCompletionTokens: Int?,
    ): ChatModel {
        val builder = AnthropicApi.Builder().baseUrl(baseUrl).apiKey(apiKey)
        val api = builder.build()

        val options =
            AnthropicChatOptions
                .builder()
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

        return AnthropicChatModel(
            api,
            options.build(),
            DefaultToolCallingManager.builder().build(),
            RetryUtils.DEFAULT_RETRY_TEMPLATE,
            observationRegistry,
        )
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
            DefaultToolCallingManager.builder().build(),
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
            DefaultToolCallingManager.builder().build(),
            observationRegistry,
            ModelManagementOptions
                .builder()
                .pullModelStrategy(PullModelStrategy.NEVER)
                .build(),
        )
    }

    companion object {
        private const val DEFAULT_TEMPERATURE = 1.0
        private const val OPENAI_DEFAULT_BASE_URL = "https://api.openai.com"
        private const val ANTHROPIC_DEFAULT_BASE_URL = "https://api.anthropic.com"
        private const val OLLAMA_DEFAULT_BASE_URL = "http://localhost:11434"
    }
}
