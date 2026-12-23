package io.whozoss.agentos.chat

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** The base URL a transcription model calls, whatever form the provider configuration uses. */
class TranscriptionModelFactoryUnitSpec :
    StringSpec({
        "a base URL written for Spring AI 1, without /v1, gets it" {
            TranscriptionModelFactory.sdkBaseUrl("https://api.openai.com") shouldBe "https://api.openai.com/v1"
            TranscriptionModelFactory.sdkBaseUrl("http://vllm-host:8000/") shouldBe "http://vllm-host:8000/v1"
        }

        "a base URL already ending with /v1 is kept" {
            TranscriptionModelFactory.sdkBaseUrl("http://vllm-host:8000/v1") shouldBe "http://vllm-host:8000/v1"
        }

        "without a base URL, OpenAI is called" {
            TranscriptionModelFactory.sdkBaseUrl(null) shouldBe "https://api.openai.com/v1"
            TranscriptionModelFactory.sdkBaseUrl("  ") shouldBe "https://api.openai.com/v1"
        }

        "the model is built for a configuration without /v1" {
            TranscriptionModelFactory().createTranscriptionModel(
                baseUrl = "http://vllm-host:8000",
                apiKey = "key",
                modelName = "whisper-1",
                headers = mapOf("X-Gateway" to "g"),
            )
        }
    })
