package io.whozoss.agentos.aiProvider

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.chat.AnthropicProperties
import io.whozoss.agentos.chat.ChatModelFactory
import io.whozoss.agentos.chat.HttpChatModel
import io.whozoss.agentos.chat.MessagesWireFormat
import io.whozoss.agentos.chat.OpenAiResponsesProperties
import io.whozoss.agentos.chat.RequestyMessagesProperties
import io.whozoss.agentos.chat.RequestyPromptCacheProperties
import io.whozoss.agentos.chat.ResponsesWireFormat
import io.whozoss.agentos.chat.sentTo
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatOptions
import org.springframework.ai.ollama.api.OllamaChatOptions
import org.springframework.ai.ollama.api.ThinkOption
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import java.util.regex.PatternSyntaxException
import kotlin.reflect.KClass

class ChatModelFactoryUnitSpec : StringSpec({

    val factory = ChatModelFactory(ObservationRegistry.NOOP, AnthropicProperties(promptCachingEnabled = true))

    // OpenAI itself gets the Responses API by default: these tests are about the chat completions model.
    val chatCompletionsFactory =
        ChatModelFactory(
            ObservationRegistry.NOOP,
            AnthropicProperties(promptCachingEnabled = true),
            openAiResponses = OpenAiResponsesProperties(enabled = false),
        )

    "createChatModel should create OpenAI chat model" {
        val model = chatCompletionsFactory.createChatModel(
            apiType = AiApiType.OpenAI,
            baseUrl = "https://api.openai.com",
            apiKey = "sk-test",
            modelName = "gpt-4",
            temperature = 0.7,
            maxCompletionTokens = null,
        )

        model.shouldNotBeNull()
        model.shouldBeInstanceOf<OpenAiChatModel>()
    }

    "createChatModel should create OpenAI chat model with null apiKey" {
        val model = chatCompletionsFactory.createChatModel(
            apiType = AiApiType.OpenAI,
            baseUrl = null,
            apiKey = null,
            modelName = "gpt-4",
        )

        model.shouldNotBeNull()
        model.shouldBeInstanceOf<OpenAiChatModel>()
    }

    "createChatModel should create Anthropic chat model" {
        val model = factory.createChatModel(
            apiType = AiApiType.Anthropic,
            baseUrl = "https://api.anthropic.com",
            apiKey = "sk-ant-test",
            modelName = "claude-3",
            temperature = 0.5,
            maxCompletionTokens = 4000,
        )

        model.shouldNotBeNull()
        model.shouldBeInstanceOf<AnthropicChatModel>()
    }

    "createChatModel should create Gemini chat model" {
        val model = factory.createChatModel(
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
        val model = factory.createChatModel(
            apiType = AiApiType.vLLM,
            baseUrl = "http://localhost:8000",
            apiKey = "sk-vllm-key",
            modelName = "meta-llama/Llama-3-8b-instruct",
        )

        model.shouldNotBeNull()
        model.shouldBeInstanceOf<OpenAiChatModel>()
    }

    "createChatModel vLLM without apiKey does not throw" {
        val model = factory.createChatModel(
            apiType = AiApiType.vLLM,
            baseUrl = "http://localhost:8000",
            apiKey = null,
            modelName = "meta-llama/Llama-3-8b-instruct",
        )

        model.shouldNotBeNull()
        model.shouldBeInstanceOf<OpenAiChatModel>()
    }

    "createChatModel should use null temperature and fall back to default" {
        val model = chatCompletionsFactory.createChatModel(
            apiType = AiApiType.OpenAI,
            baseUrl = "https://api.openai.com",
            apiKey = "key",
            modelName = "gpt-4o",
            temperature = null,
            maxCompletionTokens = null,
        )

        model.shouldNotBeNull()
        model.shouldBeInstanceOf<OpenAiChatModel>()
    }
    listOf(AiApiType.OpenAI, AiApiType.vLLM).forEach { apiType ->
        "${apiType} requests stream usage only after explicit opt in" {
            val defaultModel = factory.createChatModel(apiType, "http://localhost:8000", "test", "test")
            val nativeOptions = OpenAiChatOptions.builder().build()
            (defaultModel.defaultOptions as OpenAiChatOptions).streamOptions shouldBe nativeOptions.streamOptions
            (defaultModel.defaultOptions as OpenAiChatOptions).streamUsage shouldBe nativeOptions.streamUsage

            val enabledFactory = ChatModelFactory(
                ObservationRegistry.NOOP,
                AnthropicProperties(promptCachingEnabled = true),
                UsageConfigProperties(enabled = true),
            )
            val trackedModel = enabledFactory.createChatModel(apiType, "http://localhost:8000", "test", "test")
            (trackedModel.defaultOptions as OpenAiChatOptions).streamUsage shouldBe true
        }
    }

    // -------------------------------------------------------------------------
    // Which API: chat completions or Responses
    // -------------------------------------------------------------------------

    fun apiUsed(
        baseUrl: String?,
        apiType: AiApiType = AiApiType.OpenAI,
        modelName: String = "gpt-5",
        promptCacheTtl: PromptCacheTtl = PromptCacheTtl.STANDARD,
        using: ChatModelFactory = factory,
    ): KClass<*> {
        val model = using.createChatModel(apiType, baseUrl, "key", modelName, promptCacheTtl = promptCacheTtl)
        // The HTTP model speaks several APIs: the API it was given tells which one.
        return if (model is HttpChatModel) model.wire::class else model::class
    }

    listOf(
        null,
        "https://api.openai.com",
        "https://eu.api.openai.com",
        "https://router.eu.requesty.ai",
    ).forEach { baseUrl ->
        "OpenAI at ${baseUrl ?: "its default URL"} uses the Responses API" {
            apiUsed(baseUrl) shouldBe ResponsesWireFormat::class
        }
    }

    listOf(
        "https://llm.example.com" to AiApiType.OpenAI,
        "https://api.openai.com.evil.test" to AiApiType.OpenAI,
        "http://localhost:8000" to AiApiType.vLLM,
    ).forEach { (baseUrl, apiType) ->
        "$apiType at $baseUrl stays on chat completions" {
            apiUsed(baseUrl, apiType) shouldBe OpenAiChatModel::class
        }
    }

    "a vLLM server behind an OpenAI URL stays on chat completions" {
        apiUsed("https://api.openai.com", AiApiType.vLLM) shouldBe OpenAiChatModel::class
    }

    val requesty = "https://router.eu.requesty.ai"

    val claudeModels =
        listOf(
            "policy/claude-haiku",
            "anthropic/claude-sonnet-4-5",
            "policy/anthropic-best",
            "policy/dev-auto-claude",
            "vertex/claude-haiku-5-5@eu",
        )
    val messagesOff =
        ChatModelFactory(
            ObservationRegistry.NOOP,
            AnthropicProperties(promptCachingEnabled = true),
            requestyMessages = RequestyMessagesProperties(enabled = false),
        )

    claudeModels.forEach { modelName ->
        listOf(PromptCacheTtl.STANDARD, PromptCacheTtl.EXTENDED).forEach { ttl ->
            "Requesty uses the Messages API for $modelName with the $ttl prompt cache" {
                apiUsed(requesty, modelName = modelName, promptCacheTtl = ttl) shouldBe MessagesWireFormat::class
            }

            "Requesty goes back to chat completions for $modelName with the $ttl prompt cache when the Messages API is off" {
                apiUsed(requesty, modelName = modelName, promptCacheTtl = ttl, using = messagesOff) shouldBe OpenAiChatModel::class
            }
        }
    }

    "the Messages API gets the prompt cache choice of the user" {
        val model = factory.createChatModel(AiApiType.OpenAI, requesty, "key", "policy/claude-haiku", promptCacheTtl = PromptCacheTtl.EXTENDED)

        val body = (model as HttpChatModel).wire.body(listOf(UserMessage("Hello")), OpenAiChatOptions.builder().model("m").build(), emptyList(), false, true)

        body.at("/messages/0/content/0/cache_control/ttl").asText() shouldBe "1h"
    }

    mapOf(
        "https://api.openai.com" to ResponsesWireFormat::class,
        "https://llm.example.com" to OpenAiChatModel::class,
    ).forEach { (baseUrl, expected) ->
        "Claude model names at $baseUrl are unaffected by the Messages API" {
            claudeModels.forEach { modelName ->
                apiUsed(baseUrl, modelName = modelName) shouldBe expected
                apiUsed(baseUrl, modelName = modelName, using = messagesOff) shouldBe expected
            }
        }
    }

    "Anthropic providers keep the Spring AI Anthropic model, whatever the Messages API setting" {
        listOf(factory, messagesOff).forEach { using ->
            apiUsed(requesty, AiApiType.Anthropic, modelName = "claude-sonnet-4-5", using = using) shouldBe AnthropicChatModel::class
        }
    }

    listOf("openai/gpt-5", "openai/gpt-6.1-terra", "vertex/gemini-3.8-flash", "policy/fast").forEach { modelName ->
        listOf(PromptCacheTtl.STANDARD, PromptCacheTtl.EXTENDED).forEach { ttl ->
            "Requesty uses the Responses API for $modelName with the $ttl prompt cache" {
                apiUsed(requesty, modelName = modelName, promptCacheTtl = ttl) shouldBe ResponsesWireFormat::class
            }
        }
    }

    "a Claude-backed policy added to the model pattern uses the Messages API via Requesty" {
        val custom =
            ChatModelFactory(
                ObservationRegistry.NOOP,
                AnthropicProperties(promptCachingEnabled = true),
                requestyPromptCache = RequestyPromptCacheProperties("(?i)claude|anthropic|^policy/sonnet-with-fallback$"),
            )

        apiUsed(requesty, modelName = "policy/sonnet-with-fallback", using = custom) shouldBe MessagesWireFormat::class
        apiUsed(requesty, modelName = "policy/sonnet-with-fallback", using = factory) shouldBe ResponsesWireFormat::class
    }

    "the Claude pattern plays no role on api.openai.com" {
        apiUsed("https://api.openai.com", modelName = "anthropic/claude-sonnet-4-5") shouldBe ResponsesWireFormat::class
    }

    "disabling the Responses API puts OpenAI and Requesty back on chat completions" {
        listOf(null, "https://router.eu.requesty.ai").forEach { baseUrl ->
            apiUsed(baseUrl, using = chatCompletionsFactory) shouldBe OpenAiChatModel::class
        }
    }

    "an excluded model pattern keeps the models it matches on chat completions and no others" {
        val excluding =
            ChatModelFactory(
                ObservationRegistry.NOOP,
                AnthropicProperties(promptCachingEnabled = true),
                openAiResponses = OpenAiResponsesProperties(excludedModelPattern = "gpt-3\\.5|^legacy/"),
            )

        apiUsed(null, modelName = "gpt-3.5-turbo", using = excluding) shouldBe OpenAiChatModel::class
        apiUsed(null, modelName = "legacy/model", using = excluding) shouldBe OpenAiChatModel::class
        apiUsed(null, modelName = "gpt-5", using = excluding) shouldBe ResponsesWireFormat::class
        apiUsed(null, modelName = "new/legacy/model", using = excluding) shouldBe ResponsesWireFormat::class
    }

    "an invalid excluded model pattern fails at construction, not at the first call" {
        shouldThrow<PatternSyntaxException> { OpenAiResponsesProperties(excludedModelPattern = "gpt-(") }
    }

    "the Responses API sends the temperature only when configured, chat completions always send one" {
        fun temperature(
            factory: ChatModelFactory,
            temperature: Double?,
        ) = (factory.createChatModel(AiApiType.OpenAI, null, "key", "gpt-5", temperature = temperature).defaultOptions as OpenAiChatOptions)
            .temperature

        temperature(factory, null).shouldBeNull()
        temperature(factory, 0.3) shouldBe 0.3
        temperature(chatCompletionsFactory, null) shouldBe 1.0
    }

    // -------------------------------------------------------------------------
    // Reasoning effort
    // -------------------------------------------------------------------------

    fun optionsFor(
        apiType: AiApiType,
        effort: ReasoningEffort?,
    ) = factory.createChatModel(
        apiType = apiType,
        baseUrl = "http://localhost:8000",
        apiKey = "key",
        modelName = "test-model",
        reasoningEffort = effort,
    ).defaultOptions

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

})
