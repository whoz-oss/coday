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
    "other client and server responses keep their status" {
        listOf(400, 401, 429).forEach { status ->
            ProviderErrorClassifier.classify(response(status, "rejected").unwrapToProviderAiException(false)!!) shouldBe
                ProviderErrorClassification(ErrorEventCodes.PROVIDER_CLIENT_ERROR, status)
        }
        ProviderErrorClassifier.classify(response(503, "down").unwrapToProviderAiException(false)!!) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_SERVER_ERROR, 503)
    }
    "blocking exception messages and unknown status are classified" {
        ProviderErrorClassifier.classify(NonTransientAiException("400 - exceeds the model's maximum")) shouldBe
            ProviderErrorClassification(ErrorEventCodes.CONTEXT_TOO_LARGE, 400)
        ProviderErrorClassifier.classify(NonTransientAiException("rejected")) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_CLIENT_ERROR, null)
        ProviderErrorClassifier.classify(TransientAiException("HTTP 503 - overloaded")) shouldBe
            ProviderErrorClassification(ErrorEventCodes.PROVIDER_SERVER_ERROR, 503)
    }
})
