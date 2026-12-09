package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.caseEvent.ErrorEventCodes
import io.whozoss.agentos.util.unwrapToProviderAiException
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.nio.charset.StandardCharsets

class ProviderErrorClassifierUnitSpec : StringSpec({
    fun response(status: Int, body: String) = WebClientResponseException(status, "error", HttpHeaders.EMPTY, body.toByteArray(), StandardCharsets.UTF_8)

    "classifies hidden context overflow without exposing the body" {
        val body = "Your input is 1008537 tokens, which exceeds the model's maximum of 1000000"
        val exception = response(400, body).unwrapToProviderAiException(false)!!
        exception.message.orEmpty() shouldNotContain body
        ProviderErrorClassifier.classify(exception) shouldBe ProviderErrorClassification(ErrorEventCodes.CONTEXT_TOO_LARGE, 400)
    }
    "recognizes Anthropic and OpenAI context wording" {
        listOf("prompt is too long", "context_length_exceeded").forEach { body ->
            ProviderErrorClassifier.classify(response(400, body).unwrapToProviderAiException(false)!!) shouldBe
                ProviderErrorClassification(ErrorEventCodes.CONTEXT_TOO_LARGE, 400)
        }
    }
    "explicit input and context overflow wording is recognized on eligible statuses" {
        val bodies = listOf(
            "prompt is too long: 210000 tokens > 200000 maximum",
            """{"error":{"code":"context_length_exceeded"}}""",
            "This model's maximum context length is 8192 tokens",
            "The input token count (1200000) exceeds the maximum number of tokens allowed (1048576)",
            "Input is too long for requested model",
        )
        bodies.forEach { body ->
            ProviderErrorClassifier.classify(response(400, body).unwrapToProviderAiException(false)!!) shouldBe
                ProviderErrorClassification(ErrorEventCodes.CONTEXT_TOO_LARGE, 400)
        }
        ProviderErrorClassifier.classify(response(413, "prompt is too long").unwrapToProviderAiException(false)!!) shouldBe
            ProviderErrorClassification(ErrorEventCodes.CONTEXT_TOO_LARGE, 413)
        ProviderErrorClassifier.classify(NonTransientAiException("input is 100 tokens, which exceeds the model's maximum")) shouldBe
            ProviderErrorClassification(ErrorEventCodes.CONTEXT_TOO_LARGE, null)
    }
    "rate limits, output limits and unrelated client failures are never context overflow" {
        val examples = listOf(
            429 to "Rate limit reached: too many tokens per minute",
            429 to "prompt is too long",
            400 to "max_tokens: 200000 exceeds the maximum allowed number of output tokens 64000",
            400 to "max_tokens is too large: 9000",
            401 to "maximum context length",
            404 to "maximum context length",
            413 to "Request Entity Too Large",
            400 to "unrelated rejection",
        )
        examples.forEach { (status, body) ->
            ProviderErrorClassifier.classify(response(status, body).unwrapToProviderAiException(false)!!) shouldBe
                ProviderErrorClassification(ErrorEventCodes.PROVIDER_CLIENT_ERROR, status)
        }
        ProviderErrorClassifier.classify(response(500, "prompt is too long").unwrapToProviderAiException(false)!!) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_SERVER_ERROR, 500)
    }
    "other client and server responses keep their status" {
        listOf(400, 401, 429).forEach { status ->
            ProviderErrorClassifier.classify(response(status, "rejected").unwrapToProviderAiException(false)!!) shouldBe
                ProviderErrorClassification(ErrorEventCodes.PROVIDER_CLIENT_ERROR, status)
        }
        ProviderErrorClassifier.classify(response(503, "down").unwrapToProviderAiException(false)!!) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_SERVER_ERROR, 503)
    }
    "classifies an HTTP response at element ten but not at element eleven" {
        val httpError: Throwable = response(400, "prompt is too long")
        val chain = (1..8).fold(httpError) { cause, _ -> RuntimeException("wrapper", cause) }
        val tenth = NonTransientAiException("rejected", chain)
        val eleventh = NonTransientAiException("rejected", RuntimeException("wrapper", chain))

        ProviderErrorClassifier.classify(tenth) shouldBe ProviderErrorClassification(ErrorEventCodes.CONTEXT_TOO_LARGE, 400)
        ProviderErrorClassifier.classify(eleventh) shouldBe ProviderErrorClassification(ErrorEventCodes.PROVIDER_CLIENT_ERROR, null)
    }
    "blocking exception messages and unknown status are classified" {
        ProviderErrorClassifier.classify(NonTransientAiException("400 - exceeds the model's maximum")) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_CLIENT_ERROR, 400)
        ProviderErrorClassifier.classify(NonTransientAiException("rejected")) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_CLIENT_ERROR, null)
        ProviderErrorClassifier.classify(TransientAiException("HTTP 503 - overloaded")) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_SERVER_ERROR, 503)
    }
})
