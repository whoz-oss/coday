package io.whozoss.agentos.logging

import io.whozoss.agentos.agent.ProviderErrorClassifier
import io.whozoss.agentos.sdk.logging.safeDescription
import io.whozoss.agentos.util.causeChain
import mu.KLogger
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.reactive.function.client.WebClientResponseException
import io.whozoss.agentos.sdk.logging.errorSafe as sdkErrorSafe
import io.whozoss.agentos.sdk.logging.infoSafe as sdkInfoSafe
import io.whozoss.agentos.sdk.logging.warnSafe as sdkWarnSafe

/*
 * The WARN/ERROR versus DEBUG split of a failure is implemented once, in the SDK (`io.whozoss.agentos.sdk.logging`, see its
 * KDoc for the contract of `message` and `detail`), so that the plugins use the very same one. These three functions keep the
 * names and the import of the service call sites and add what only the service can read: the HTTP status of a provider
 * response.
 */

/** [io.whozoss.agentos.sdk.logging.warnSafe], with the HTTP status of a provider error added to the description. */
fun KLogger.warnSafe(
    e: Throwable? = null,
    detail: () -> Any? = { null },
    message: () -> Any?,
) = sdkWarnSafe(e, detail, describe = { it.serviceDescription() }, message = message)

/** [warnSafe] at INFO. */
fun KLogger.infoSafe(
    e: Throwable? = null,
    detail: () -> Any? = { null },
    message: () -> Any?,
) = sdkInfoSafe(e, detail, describe = { it.serviceDescription() }, message = message)

/** [warnSafe] at ERROR. */
fun KLogger.errorSafe(
    e: Throwable? = null,
    detail: () -> Any? = { null },
    message: () -> Any?,
) = sdkErrorSafe(e, detail, describe = { it.serviceDescription() }, message = message)

/**
 * The SDK description (class, root cause class, first line of our own code), followed by the HTTP status when the failure
 * comes from a provider response: a rate limit, an authentication failure and a 5xx are the useful diagnosis of a provider
 * error. Reuses [ProviderErrorClassifier] so that the status is read the same way for the events shown in the case and for
 * the logs.
 */
internal fun Throwable.serviceDescription(): String =
    listOfNotNull(safeDescription(), httpStatusOrNull()?.let { "HTTP $it" }).joinToString(", ")

/**
 * The HTTP status of the provider response this failure comes from, or null. Read only when the chain holds an HTTP
 * response exception or a Spring AI provider exception, so that a message that merely starts with three digits is never
 * taken for a status.
 */
private fun Throwable.httpStatusOrNull(): Int? =
    causeChain()
        .any {
            it is WebClientResponseException ||
                it is RestClientResponseException ||
                it is TransientAiException ||
                it is NonTransientAiException
        }.takeIf { it }
        ?.let { runCatching { ProviderErrorClassifier.classify(this).httpStatus }.getOrNull() }
