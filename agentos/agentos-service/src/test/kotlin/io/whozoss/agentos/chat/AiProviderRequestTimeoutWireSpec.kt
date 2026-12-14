package io.whozoss.agentos.chat

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.prompt.Prompt
import java.time.Duration

/**
 * Wire spec of `agentos.ai-provider.request-timeout`: the value must reach the HTTP client of the provider SDK, not
 * only the options. A stub answers after a delay: a timeout shorter than the delay cuts the call, a longer one lets it
 * through. Without the setting, Spring AI 2 cuts every call at 60 seconds.
 */
class AiProviderRequestTimeoutWireSpec :
    StringSpec({
        val stub = ProviderStubServer().also { it.start() }
        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        fun chatModel(
            apiType: AiApiType,
            timeout: Duration,
            api: ModelApi? = null,
        ) = ChatModelFactory(
            ObservationRegistry.NOOP,
            AnthropicProperties(promptCachingEnabled = false),
            aiProviderProperties = AiProviderProperties(requestTimeout = timeout),
        ).createChatModel(
            apiType = apiType,
            baseUrl = stub.baseUrl,
            apiKey = "sk-test",
            modelName = "m",
            maxCompletionTokens = 64,
            api = api,
        )

        val prompt = Prompt(listOf(UserMessage("Hello")))

        listOf(AiApiType.OpenAI, AiApiType.vLLM, AiApiType.Anthropic).forEach { apiType ->
            "$apiType: a call slower than the request timeout is cut" {
                stub.responseDelayMs = 1_500
                shouldThrowAny { chatModel(apiType, Duration.ofMillis(300)).call(prompt) }
            }

            "$apiType: the same slow call succeeds when the request timeout is longer than the delay" {
                stub.responseDelayMs = 1_500
                chatModel(apiType, Duration.ofSeconds(30)).call(prompt).result?.output?.text shouldBe "Done"
            }
        }

        "Responses API: a call slower than the request timeout is cut, streamed or not" {
            stub.responseDelayMs = 1_500
            val model = chatModel(AiApiType.OpenAI, Duration.ofMillis(300), ModelApi.RESPONSES)
            shouldThrowAny { model.call(prompt) }
            shouldThrowAny { model.stream(prompt).blockLast() }
        }
    })
