package io.whozoss.agentos.logging

import io.whozoss.agentos.agent.ProviderErrorClassifier
import io.whozoss.agentos.util.causeChain
import mu.KLogger
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.reactive.function.client.WebClientResponseException

/**
 * Logs a failure above DEBUG without the content its exception can carry (see "Log volume", rule 8, in `AGENTOS.md`).
 *
 * `logger.error(e) { ... }` prints the throwable, and logback renders its message and the messages of its causes in the
 * stack trace. For a provider call, a tool, a file, a URL or a config value, those messages echo the prompt, the
 * payload, the path (with the OS user name) or the secret. These two functions are the way to log such a failure:
 *
 * - at WARN / ERROR: [message], then the exception class, the HTTP status when the exception comes from a provider
 *   response (a rate limit, an authentication failure and a 5xx are the useful diagnosis of a provider error) and the
 *   first line of our own code it went through (`CaseRuntime.kt:731`). No throwable, no exception message;
 * - at DEBUG: [message], [detail] and the exception message, with the full throwable.
 *
 * Contract of [message]: our ids, the operation and counts only. It is evaluated for both levels and must never
 * interpolate `e.message`, a path, a URL, a config value, a user text or a model/tool output.
 * [message] must also be pure (no side effect, no counter, no consumption of a stream): it is evaluated twice, once for
 * the WARN/ERROR line and once for the DEBUG one.
 * [detail] is for what is useful to diagnose but not safe to ship: an absolute path, a URL, a command. It is evaluated
 * at DEBUG only.
 *
 * Use `logger.warn(e)` / `logger.error(e)` directly only when the exception comes from our own code with a fixed text, or
 * from infrastructure whose message cannot carry user content (a refused database connection, a store failing on ids),
 * and say so where it is.
 */
fun KLogger.warnSafe(
    e: Throwable,
    detail: () -> Any? = { null },
    message: () -> Any?,
) {
    warn { "${message()} (${e.safeDescription()})" }
    debug(e) { debugLine(message(), detail(), e) }
}

/** [warnSafe] at ERROR. */
fun KLogger.errorSafe(
    e: Throwable,
    detail: () -> Any? = { null },
    message: () -> Any?,
) {
    error { "${message()} (${e.safeDescription()})" }
    debug(e) { debugLine(message(), detail(), e) }
}

private fun debugLine(
    message: Any?,
    detail: Any?,
    e: Throwable,
): String = listOfNotNull(message?.toString(), detail?.toString(), e.message).joinToString(": ")

/** The package whose frames are ours: the first one of a stack trace says where the failure went through. */
private const val OWN_PACKAGE = "io.whozoss.agentos"

/**
 * What can be said of a failure without quoting it: its class, the class of its root cause when it differs (an
 * `McpConnectionException <- TimeoutException` says more than either alone), its HTTP status when it comes from a provider
 * response, and the first line of our own code in its stack trace. Class names only, never a message. Reuses
 * [ProviderErrorClassifier] so that the status is read the same way for the events shown in the case and for the logs.
 */
internal fun Throwable.safeDescription(): String {
    val status = httpStatusOrNull()
    val origin = stackTrace.firstOrNull { it.className.startsWith(OWN_PACKAGE) }
    val top = this::class.simpleName ?: "Throwable"
    val root = causeChain().lastOrNull()?.takeIf { it !== this }?.let { it::class.simpleName }?.takeIf { it != top }
    return listOfNotNull(
        root?.let { "$top <- $it" } ?: top,
        status?.let { "HTTP $it" },
        origin?.let { "at ${it.fileName}:${it.lineNumber}" },
    ).joinToString(", ")
}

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
