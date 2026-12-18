package io.whozoss.agentos.agent

import io.whozoss.agentos.sdk.caseEvent.ErrorEventCodes
import io.whozoss.agentos.util.causeChain
import org.springframework.ai.retry.TransientAiException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.reactive.function.client.WebClientResponseException

internal data class ProviderErrorClassification(val code: String, val httpStatus: Int?)

internal object ProviderErrorClassifier {
    private val statusPattern = Regex("""^\s*(?:HTTP\s+)?([45]\d{2})\b""", RegexOption.IGNORE_CASE)
    private val contextOverflow = Regex(
        """context_length_exceeded|maximum context length|context window (?:of|is|exceeded|limit)|prompt is too long|input is too long|input is \d+ tokens.{0,80}exceeds the model'?s maximum|input token count.{0,40}exceeds the maximum number of tokens""",
        RegexOption.IGNORE_CASE,
    )

    fun classify(e: Throwable): ProviderErrorClassification {
        val response = e.causeChain()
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
        // The causes too: the message of [e] leaves the provider body out when it must not be shown.
        val text = (listOf(body) + e.causeChain().map { it.message }).filterNotNull().joinToString(" ")
        val server = e is TransientAiException || (status != null && status >= 500)
        val overflowStatus = status == 400 || status == 413 || (status == null && e !is TransientAiException)
        val code = when {
            server -> ErrorEventCodes.PROVIDER_SERVER_ERROR
            overflowStatus && contextOverflow.containsMatchIn(text) -> ErrorEventCodes.CONTEXT_TOO_LARGE
            else -> ErrorEventCodes.PROVIDER_CLIENT_ERROR
        }
        return ProviderErrorClassification(code, status)
    }
}
