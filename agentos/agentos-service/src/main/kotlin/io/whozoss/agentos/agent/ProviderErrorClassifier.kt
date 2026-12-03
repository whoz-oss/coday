package io.whozoss.agentos.agent

import io.whozoss.agentos.sdk.caseEvent.ErrorEventCodes
import org.springframework.ai.retry.TransientAiException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.reactive.function.client.WebClientResponseException

internal data class ProviderErrorClassification(val code: String, val httpStatus: Int?)

internal object ProviderErrorClassifier {
    private val statusPattern = Regex("""^\s*(?:HTTP\s+)?([45]\d{2})\b""", RegexOption.IGNORE_CASE)
    private val contextOverflow = Regex(
        """context[_ ]length|context window|maximum context|prompt is too long|input is too long|too many (?:input )?tokens|exceeds the (?:model'?s )?maximum|exceeds the maximum number of tokens""",
        RegexOption.IGNORE_CASE,
    )

    fun classify(e: Throwable): ProviderErrorClassification {
        val response = generateSequence(e) { it.cause }.take(10)
            .firstOrNull { it is WebClientResponseException || it is RestClientResponseException }
        val status = when (response) {
            is WebClientResponseException -> response.statusCode.value()
            is RestClientResponseException -> response.statusCode.value()
            else -> statusPattern.find(e.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        }
        val body = when (response) {
            is WebClientResponseException -> response.responseBodyAsString
            is RestClientResponseException -> response.responseBodyAsString
            else -> null
        }
        val text = listOfNotNull(body, e.message).joinToString(" ")
        val server = e is TransientAiException || (status != null && status >= 500)
        val code = when {
            !server && contextOverflow.containsMatchIn(text) -> ErrorEventCodes.CONTEXT_TOO_LARGE
            server -> ErrorEventCodes.PROVIDER_SERVER_ERROR
            else -> ErrorEventCodes.PROVIDER_CLIENT_ERROR
        }
        return ProviderErrorClassification(code, status)
    }
}
