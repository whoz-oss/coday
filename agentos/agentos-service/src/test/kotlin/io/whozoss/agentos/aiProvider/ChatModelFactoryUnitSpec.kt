package io.whozoss.agentos.aiProvider

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.chat.AiProviderProperties
import io.whozoss.agentos.chat.AnthropicProperties
import io.whozoss.agentos.chat.ChatModelFactory
import io.whozoss.agentos.chat.sentTo
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatOptions
import org.springframework.ai.ollama.api.OllamaChatOptions
import org.springframework.ai.ollama.api.ThinkOption
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions
import java.time.Duration

class ChatModelFactoryUnitSpec :
    StringSpec({

        val factory = ChatModelFactory(ObservationRegistry.NOOP, AnthropicProperties(promptCachingEnabled = true))

        "createChatModel should create OpenAI chat model" {
            val model =
                factory.createChatModel(
                    apiType = AiApiType.OpenAI,
                    baseUrl = "https://api.openai.com",
                    apiKey = "sk-test",
                    modelName = "gpt-4",
                    temperature = 0.7,
                    maxCompletionTokens = null,
                    api = ModelApi.CHAT_COMPLETIONS,
                )

            model.shouldNotBeNull()
            model.options.shouldBeInstanceOf<OpenAiChatOptions>()
        }

        "createChatModel should create OpenAI chat model with null apiKey" {
            val model =
                factory.createChatModel(
                    apiType = AiApiType.OpenAI,
                    baseUrl = null,
                    apiKey = null,
                    modelName = "gpt-4",
                    api = ModelApi.CHAT_COMPLETIONS,
                )

            model.shouldNotBeNull()
            model.options.shouldBeInstanceOf<OpenAiChatOptions>()
        }

        "createChatModel should create Anthropic chat model" {
            val model =
                factory.createChatModel(
                    apiType = AiApiType.Anthropic,
                    baseUrl = "https://api.anthropic.com",
                    apiKey = "sk-ant-test",
                    modelName = "claude-3",
                    temperature = 0.5,
                    maxCompletionTokens = 4000,
                )

            model.shouldNotBeNull()
            model.options.shouldBeInstanceOf<AnthropicChatOptions>()
        }

        "createChatModel should create Gemini chat model" {
            val model =
                factory.createChatModel(
                    apiType = AiApiType.Gemini,
                    baseUrl = null,
                    apiKey = "google-key",
                    modelName = "gemini-pro",
                    temperature = 0.5,
                    maxCompletionTokens = null,
                )

            model.shouldNotBeNull()
            model.shouldBeInstanceOf<GoogleGenAiChatModel>()
        }

        "createChatModel vLLM with apiKey works normally" {
            val model =
                factory.createChatModel(
                    apiType = AiApiType.vLLM,
                    baseUrl = "http://localhost:8000",
                    apiKey = "sk-vllm-key",
                    modelName = "meta-llama/Llama-3-8b-instruct",
                )

            model.shouldNotBeNull()
            model.options.shouldBeInstanceOf<OpenAiChatOptions>()
        }

        "createChatModel vLLM without apiKey does not throw" {
            val model =
                factory.createChatModel(
                    apiType = AiApiType.vLLM,
                    baseUrl = "http://localhost:8000",
                    apiKey = null,
                    modelName = "meta-llama/Llama-3-8b-instruct",
                )

            model.shouldNotBeNull()
            model.options.shouldBeInstanceOf<OpenAiChatOptions>()
        }

        "createChatModel should use null temperature and fall back to default" {
            val model =
                factory.createChatModel(
                    apiType = AiApiType.OpenAI,
                    baseUrl = "https://api.openai.com",
                    apiKey = "key",
                    modelName = "gpt-4o",
                    temperature = null,
                    maxCompletionTokens = null,
                    api = ModelApi.CHAT_COMPLETIONS,
                )

            model.shouldNotBeNull()
            model.options.shouldBeInstanceOf<OpenAiChatOptions>()
        }

        listOf(AiApiType.OpenAI, AiApiType.vLLM).forEach { apiType ->
            "$apiType requests stream usage only after explicit opt in" {
                val defaultModel = factory.createChatModel(apiType, "http://localhost:8000", "test", "test")
                val nativeOptions = OpenAiChatOptions.builder().build()
                (defaultModel.options as OpenAiChatOptions).streamOptions shouldBe nativeOptions.streamOptions

                val enabledFactory =
                    ChatModelFactory(
                        ObservationRegistry.NOOP,
                        AnthropicProperties(promptCachingEnabled = true),
                        UsageConfigProperties(enabled = true),
                    )
                val trackedModel = enabledFactory.createChatModel(apiType, "http://localhost:8000", "test", "test")
                (trackedModel.options as OpenAiChatOptions).streamOptions?.includeUsage() shouldBe true
            }

            "$apiType base URL is normalised for the official OpenAI SDK (Spring AI 1.x appended /v1 itself)" {
                listOf("http://localhost:8000", "http://localhost:8000/", "http://localhost:8000/v1", "http://localhost:8000/v1/")
                    .forEach { configured ->
                        val model = factory.createChatModel(apiType, configured, "test", "test")
                        (model.options as OpenAiChatOptions).baseUrl shouldBe "http://localhost:8000/v1"
                    }
            }
        }

        "OpenAI default base URL targets the public API v1 endpoint" {
            val model = factory.createChatModel(AiApiType.OpenAI, null, "test", "test", api = ModelApi.CHAT_COMPLETIONS)
            (model.options as OpenAiChatOptions).baseUrl shouldBe "https://api.openai.com/v1"
        }

        // -------------------------------------------------------------------------
        // API of an OpenAI provider
        // -------------------------------------------------------------------------

        data class Route(
            val baseUrl: String?,
            val model: String,
            val api: ModelApi?,
            val expected: ModelApi,
        )

        listOf(
            Route(null, "gpt-5", null, ModelApi.RESPONSES),
            Route("https://api.openai.com", "gpt-5", null, ModelApi.RESPONSES),
            Route("https://EU.api.openai.com/v1/", "gpt-5", null, ModelApi.RESPONSES),
            Route("https://api.openai.com.example.org/v1", "gpt-5", null, ModelApi.CHAT_COMPLETIONS),
            Route("https://router.eu.requesty.ai/v1", "openai/gpt-5", null, ModelApi.RESPONSES),
            Route("https://router.requesty.ai", "vertex/gemini-3.8-flash", null, ModelApi.RESPONSES),
            Route("https://router.requesty.ai/v1", "bedrock/Claude-sonnet-4-5", null, ModelApi.MESSAGES),
            Route("https://router.requesty.ai/v1", "policy/anthropic-first", null, ModelApi.MESSAGES),
            Route("https://gateway.example.org/v1", "gpt-5", null, ModelApi.CHAT_COMPLETIONS),
            Route("https://gateway.example.org/v1", "claude-sonnet-5-5", null, ModelApi.CHAT_COMPLETIONS),
            Route("https://gateway.example.org/v1", "claude-sonnet-5-5", ModelApi.MESSAGES, ModelApi.MESSAGES),
            Route("https://api.openai.com", "gpt-5", ModelApi.CHAT_COMPLETIONS, ModelApi.CHAT_COMPLETIONS),
            Route("https://gateway.example.org/v1", "gpt-5", ModelApi.RESPONSES, ModelApi.RESPONSES),
            Route("https://router.requesty.ai/v1", "anthropic/claude-sonnet-4-5", ModelApi.RESPONSES, ModelApi.RESPONSES),
        ).forEach { (baseUrl, model, api, expected) ->
            "$model at ${baseUrl ?: "the default URL"}, set to ${api ?: "Auto"}, is called through $expected" {
                val options = factory.createChatModel(AiApiType.OpenAI, baseUrl, "key", model, api = api).options
                when (expected) {
                    ModelApi.RESPONSES -> options.shouldBeInstanceOf<OpenAiResponsesChatOptions>()
                    ModelApi.MESSAGES -> options.shouldBeInstanceOf<AnthropicChatOptions>()
                    ModelApi.CHAT_COMPLETIONS -> options.shouldBeInstanceOf<OpenAiChatOptions>()
                }
            }
        }

        // -------------------------------------------------------------------------
        // Reasoning effort
        // -------------------------------------------------------------------------

        fun optionsFor(
            apiType: AiApiType,
            effort: ReasoningEffort?,
        ) = factory
            .createChatModel(
                apiType = apiType,
                baseUrl = "http://localhost:8000",
                apiKey = "key",
                modelName = "test-model",
                reasoningEffort = effort,
            ).options

        "OpenAI sends the reasoning effort verbatim in lowercase and nothing by default" {
            (optionsFor(AiApiType.OpenAI, ReasoningEffort.XHIGH) as OpenAiChatOptions).reasoningEffort shouldBe "xhigh"
            (optionsFor(AiApiType.OpenAI, ReasoningEffort.NONE) as OpenAiChatOptions).reasoningEffort shouldBe "none"
            (optionsFor(AiApiType.OpenAI, null) as OpenAiChatOptions).reasoningEffort.shouldBeNull()
        }

        "vLLM keeps thinking off by default and for NONE, and turns it on with the level otherwise" {
            listOf(null, ReasoningEffort.NONE).forEach { effort ->
                val off = optionsFor(AiApiType.vLLM, effort) as OpenAiChatOptions
                off.reasoningEffort.shouldBeNull()
                off.extraBody shouldBe mapOf("chat_template_kwargs" to mapOf("enable_thinking" to false))
            }

            val on = optionsFor(AiApiType.vLLM, ReasoningEffort.MEDIUM) as OpenAiChatOptions
            on.reasoningEffort shouldBe "medium"
            on.extraBody shouldBe mapOf("chat_template_kwargs" to mapOf("enable_thinking" to true))
        }

        "vLLM sends XHIGH and MAX as high, the highest level its request schema accepts" {
            listOf(ReasoningEffort.HIGH, ReasoningEffort.XHIGH, ReasoningEffort.MAX).forEach { effort ->
                (optionsFor(AiApiType.vLLM, effort) as OpenAiChatOptions).reasoningEffort shouldBe "high"
            }
        }

        "Ollama keeps thinking off by default and for NONE, and maps the other levels to its three levels" {
            mapOf(
                null to ThinkOption.ThinkBoolean.DISABLED,
                ReasoningEffort.NONE to ThinkOption.ThinkBoolean.DISABLED,
                ReasoningEffort.LOW to ThinkOption.ThinkLevel.LOW,
                ReasoningEffort.MEDIUM to ThinkOption.ThinkLevel.MEDIUM,
                ReasoningEffort.HIGH to ThinkOption.ThinkLevel.HIGH,
                ReasoningEffort.XHIGH to ThinkOption.ThinkLevel.HIGH,
                ReasoningEffort.MAX to ThinkOption.ThinkLevel.HIGH,
            ).forEach { (effort, expected) ->
                (optionsFor(AiApiType.Ollama, effort) as OllamaChatOptions).thinkOption shouldBe expected
            }
        }

        "Gemini ignores the reasoning effort and keeps its thinking settings unset" {
            val options = optionsFor(AiApiType.Gemini, ReasoningEffort.HIGH) as GoogleGenAiChatOptions
            options.thinkingLevel.shouldBeNull()
            options.thinkingBudget.shouldBeNull()
        }

        "sentTo gives the level each API receives: verbatim on OpenAI, high at most on vLLM and Ollama, none elsewhere" {
            ReasoningEffort.MAX.sentTo(AiApiType.OpenAI) shouldBe ReasoningEffort.MAX
            ReasoningEffort.MAX.sentTo(AiApiType.vLLM) shouldBe ReasoningEffort.HIGH
            ReasoningEffort.XHIGH.sentTo(AiApiType.Ollama) shouldBe ReasoningEffort.HIGH
            ReasoningEffort.MEDIUM.sentTo(AiApiType.Ollama) shouldBe ReasoningEffort.MEDIUM
            ReasoningEffort.HIGH.sentTo(AiApiType.Anthropic).shouldBeNull()
            ReasoningEffort.HIGH.sentTo(AiApiType.Gemini).shouldBeNull()
        }

        "Anthropic ignores the reasoning effort and keeps thinking unset" {
            (optionsFor(AiApiType.Anthropic, ReasoningEffort.HIGH) as AnthropicChatOptions).thinking.shouldBeNull()
        }
    
        // -------------------------------------------------------------------------
        // Request timeout
        // -------------------------------------------------------------------------

        fun timeoutOf(
            apiType: AiApiType,
            properties: AiProviderProperties,
        ): Duration? {
            val options =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    aiProviderProperties = properties,
                ).createChatModel(apiType, "http://localhost:8000", "key", "test-model").options
            return when (options) {
                is OpenAiChatOptions -> options.timeout
                is AnthropicChatOptions -> options.timeout
                else -> error("unexpected options ${options::class}")
            }
        }

        listOf(AiApiType.OpenAI, AiApiType.vLLM, AiApiType.Anthropic).forEach { apiType ->
            "$apiType gets 10 minutes by default, not the 60 seconds of Spring AI 2" {
                timeoutOf(apiType, AiProviderProperties()) shouldBe Duration.ofMinutes(10)
            }

            "$apiType uses the configured request timeout" {
                timeoutOf(apiType, AiProviderProperties(requestTimeout = Duration.ofMinutes(25))) shouldBe Duration.ofMinutes(25)
            }
        }
    })
