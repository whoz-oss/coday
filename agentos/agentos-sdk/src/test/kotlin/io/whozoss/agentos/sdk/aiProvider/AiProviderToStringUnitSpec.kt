package io.whozoss.agentos.sdk.aiProvider

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.api.aiProvider.AiProviderDto

class AiProviderToStringUnitSpec :
    StringSpec({
        timeout = 5000

        val apiKey = "sk-key-that-must-not-leak"
        val headerValue = "Bearer header-that-must-not-leak"

        "AiProvider masks the api key and the values of its headers, but keeps the header names" {
            val provider =
                AiProvider(
                    name = "openai",
                    apiType = AiApiType.OpenAI,
                    apiKey = apiKey,
                    headers = mapOf("Authorization" to headerValue),
                )

            provider.toString() shouldNotContain apiKey
            provider.toString() shouldNotContain headerValue
            provider.toString() shouldContain "openai"
            provider.toString() shouldContain "Authorization"
        }

        "AiProviderDto masks the api key and the values of its headers" {
            val dto =
                AiProviderDto(
                    name = "openai",
                    apiType = AiApiType.OpenAI,
                    apiKey = apiKey,
                    headers = mapOf("x-api-key" to headerValue),
                )

            dto.toString() shouldNotContain apiKey
            dto.toString() shouldNotContain headerValue
            dto.toString() shouldContain "openai"
            dto.toString() shouldContain "x-api-key"
        }

        "toString does not change equality" {
            val provider = AiProvider(name = "p", apiType = AiApiType.Anthropic, apiKey = apiKey)

            (provider == provider.copy()) shouldBe true
        }
    })
