package io.whozoss.agentos.util

import com.anthropic.errors.AnthropicException
import com.openai.errors.OpenAIException
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import kotlinx.coroutines.CancellationException
import mu.KotlinLogging
import org.springframework.ai.openai.responses.OpenAiResponsesException
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.Exceptions

private val logger = KotlinLogging.logger {}

/** Maximum number of response-body characters retained in diagnostic logs and in the user-facing message. */
private const val MAX_BODY_CHARS = 4_000

/** Marker appended when the response body is truncated. */
private const val TRUNCATION_MARKER = "…[truncated]"

/** Replacement of a masked secret. */
private const val MASK = "***"

/** Separates the status line from the provider body in the propagated message. */
private const val BODY_PREFIX = " — provider response: "

/** The HTTP status of an answer that failed while it was streamed. */
private const val STREAMED = 200

/**
 * Unwraps the throwable chain (Reactor envelope + cause chain) looking for a
 * [WebClientResponseException] or a [ProviderCallException] that signals a
 * provider-side error on a streaming call.
 *
 * Returns:
 * - [NonTransientAiException] for 4xx responses (the request is faulty — retrying is useless).
 * - [TransientAiException] for 5xx responses (provider-side failure — may be retried), and for an answer that was cut
 *   or failed while it was streamed.
 * - `null` for anything else, including [CancellationException] (which must never be swallowed).
 *
 * The message is `"<status> from <method> <uri>"`. When [exposeBody] is true and the provider answered with a
 * body, ` — provider response: <body>` follows, the body being trimmed, whitespace-collapsed, secret-masked and
 * bounded (see [sanitizeProviderBody]). When [exposeBody] is false (the default) the body is never part of the
 * message, and is retained only in a bounded DEBUG log.
 *
 * Reactor frequently wraps exceptions via [Exceptions.propagate] or composite exceptions.
 * [Exceptions.unwrap] strips the Reactor envelope (one level). If the root cause is still
 * not a [WebClientResponseException], the function inspects up to [MAX_CAUSE_DEPTH] throwables
 * per [causeChain] walk, including the root.
 *
 * [CancellationException] is never converted: Kotlin coroutine cancellation must propagate
 * unchanged so the cooperative cancellation protocol is respected.
 */
fun Throwable.unwrapToProviderAiException(exposeBody: Boolean = false): Exception? {
    // Coroutine cancellation must never be swallowed or converted.
    if (this is CancellationException) return null

    // Walk the cause chain, starting with the Reactor-unwrapped root.
    val unwrapped = Exceptions.unwrap(this)
    return findWebClientException(unwrapped, exposeBody)
        ?: findWebClientException(this, exposeBody)
        ?: causeChain().filterIsInstance<ProviderCallException>().firstOrNull()?.toProviderAiException(exposeBody)
}

/**
 * A failed call through a provider SDK: the [url] it went to, null when nothing was sent, and the [api] chosen for the
 * model, null for a provider type that has only one.
 */
internal class ProviderCallException(
    val url: String?,
    val api: ModelApi?,
    override val cause: Throwable,
) : RuntimeException(cause.message, cause)

/** The SDK messages start with the status. An error inside the stream of an answer has the 200 of that answer. */
private val SDK_STATUS = Regex("""^(\d{3}): """)

/** The codes of an error inside a stream that sending the request again would not solve. */
private val REJECTED_CODE = Regex("context_length_exceeded|invalid_")

/** A 400 that names an endpoint, e.g. "only supported in v1/responses and not in v1/chat/completions". */
private val ENDPOINT = Regex("""/(responses|messages|chat/completions)\b""")

/**
 * The failure of a provider SDK as a Spring AI exception, with the same message as for a [WebClientResponseException].
 * Null when the cause is not one: a bug of ours must not read as a provider failure.
 */
private fun ProviderCallException.toProviderAiException(exposeBody: Boolean): Exception? {
    val error =
        cause.causeChain().firstOrNull { it is OpenAIException || it is AnthropicException || it is OpenAiResponsesException }
            ?: return null
    val text = error.message.orEmpty()
    val status = if (error is OpenAiResponsesException) STREAMED else SDK_STATUS.find(text)?.groupValues?.get(1)?.toInt()
    val wrongApi = api != null && (status == 404 || status == 405 || (status == 400 && ENDPOINT.containsMatchIn(text)))
    val message =
        buildString {
            when (status) {
                null -> append("No complete answer from POST $url: ${(error.cause ?: error).message}")
                STREAMED -> append("Error inside the answer from POST $url")
                else -> append("$status from POST $url")
            }
            if (wrongApi) append(" — this model is called through the $api API: if the provider does not have it, change the API of the model")
            if (exposeBody && status != null) append(BODY_PREFIX + sanitizeProviderBody(text.replace(SDK_STATUS, "")))
        }
    val rejected = status in 400..499 || (error is OpenAiResponsesException && REJECTED_CODE.containsMatchIn(error.code.orEmpty()))
    return if (rejected) NonTransientAiException(message, this) else TransientAiException(message, this)
}

/** Returns the first [WebClientResponseException] in the bounded [causeChain] as a Spring AI exception. */
private fun findWebClientException(
    root: Throwable,
    exposeBody: Boolean,
): Exception? = root.causeChain().filterIsInstance<WebClientResponseException>().firstOrNull()?.toProviderAiException(exposeBody)

/**
 * Converts a [WebClientResponseException] to the appropriate Spring AI exception type.
 *
 * The provider response body may contain sensitive data: it is part of the propagated message only when
 * [exposeBody] is true (`agentos.ai-provider-errors.expose-response-body`), and then only sanitized by
 * [sanitizeProviderBody]. Whatever the flag, the (unmasked) body goes to a bounded DEBUG log.
 */
private fun WebClientResponseException.toProviderAiException(exposeBody: Boolean): Exception {
    val rawBody = responseBodyAsString
    logger.debug {
        val body =
            rawBody
                .take(MAX_BODY_CHARS + TRUNCATION_MARKER.length)
                .let { raw ->
                    if (raw.length > MAX_BODY_CHARS) raw.take(MAX_BODY_CHARS) + TRUNCATION_MARKER else raw
                }.ifBlank { "<empty body>" }
        "Provider error response body for $statusCode from ${request?.method} ${request?.uri}: $body"
    }
    val statusLine = "$statusCode from ${request?.method} ${request?.uri}"
    val sanitizedBody = if (exposeBody) sanitizeProviderBody(rawBody) else ""
    val message = if (sanitizedBody.isEmpty()) statusLine else "$statusLine$BODY_PREFIX$sanitizedBody"
    return when {
        statusCode.is4xxClientError -> NonTransientAiException(message, this)
        else -> TransientAiException(message, this)
    }
}

private val BEARER_TOKEN = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")

/** `sk-...`-style keys: OpenAI, Anthropic (`sk-ant-`), OpenRouter (`sk-or-`), Requesty... */
private val SK_KEY = Regex("""\bsk-[A-Za-z0-9_-]{8,}""")

/** A JSON string value whose field name looks like a credential: `"api_key": "..."`, `"apiKey"`, `"Authorization"`... */
private val SECRET_JSON_FIELD =
    Regex(
        """(?i)("[\w.-]*(?:api[_-]?key|authorization|secret|password|access[_-]?token)[\w.-]*"\s*:\s*)"(?:[^"\\]|\\.)*"""",
    )

/** Plain-text `api_key=...` / `authorization: ...` pairs, as found in non-JSON error pages. */
private val SECRET_KEY_VALUE =
    Regex("""(?i)\b(api[_-]?key|authorization)(\s*[=:]\s*)[^\s,;"']+""")

private val WHITESPACE = Regex("""\s+""")

/**
 * Makes a provider response body fit to be shown to the users of a case.
 *
 * In order: masks the secrets (`Bearer <token>`, `sk-...` keys, JSON fields named like `api_key`, `apiKey`,
 * `authorization`, `secret`, `password`, `access_token`, plain `api_key=...` pairs), collapses every run of
 * whitespace to one space so that a pretty-printed body stays readable on one line, trims, and bounds the result
 * to [MAX_BODY_CHARS] characters followed by a truncation marker. Masking comes first so that a secret cut by the
 * bound cannot escape the patterns.
 *
 * Returns an empty string for a blank body.
 */
internal fun sanitizeProviderBody(raw: String): String {
    val masked =
        raw
            .replace(BEARER_TOKEN, "Bearer $MASK")
            .replace(SK_KEY, "sk-$MASK")
            .replace(SECRET_JSON_FIELD, "$1\"$MASK\"")
            .replace(SECRET_KEY_VALUE, "$1$2$MASK")
    val compact = masked.replace(WHITESPACE, " ").trim()
    return if (compact.length > MAX_BODY_CHARS) compact.take(MAX_BODY_CHARS) + TRUNCATION_MARKER else compact
}
