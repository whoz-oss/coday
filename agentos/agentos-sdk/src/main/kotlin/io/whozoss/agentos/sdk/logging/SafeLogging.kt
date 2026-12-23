package io.whozoss.agentos.sdk.logging

import org.slf4j.Logger
import java.util.Collections
import java.util.IdentityHashMap

/*
 * Safe logging for the service and the plugins (see "Log volume", rule 8, in `AGENTOS.md`).
 *
 * The functions are extensions on [org.slf4j.Logger]: the `KLogger` of kotlin-logging is one, so `logger.warnSafe(e) { ... }`
 * works unchanged in every plugin and in the service. The SDK declares slf4j-api `compileOnly`: it is provided by the host.
 */

/** Longest chain of causes inspected for the root cause. */
private const val MAX_CAUSE_DEPTH = 10

/** The package whose frames are ours: the first one of a stack trace says where the failure went through. */
private const val OWN_PACKAGE = "io.whozoss.agentos"

/** Default number of items [forLog] shows. */
const val DEFAULT_LOGGED_ITEMS = 10

/** Default length [cutForLog] keeps. */
const val DEFAULT_LOGGED_CHARS = 500

/**
 * Logs a failure at WARN without the content its exception can carry.
 *
 * `logger.warn(e) { ... }` prints the throwable, and logback renders its message and the messages of its causes in the
 * stack trace. For a provider call, a tool, a file, a URL or a config value, those messages echo the prompt, the payload,
 * the path (with the OS user name) or the secret. This function is the way to log such a failure:
 *
 * - at WARN: [message], then [describe] of the exception (by default [safeDescription]: the exception class, the class of
 *   its root cause and the first line of our own code it went through). No throwable, no exception message. Without [e],
 *   [message] alone;
 * - at DEBUG: [message], [detail] and the exception message, with the full throwable. When there is neither exception nor
 *   [detail], no DEBUG line is written: it would only repeat the WARN one.
 *
 * Contract of [message]: our ids, the operation and counts only. It is evaluated for both levels and must never
 * interpolate `e.message`, a path, a URL, a config value, a user text or a model/tool output. It must also be pure (no side
 * effect, no counter, no consumption of a stream): it is evaluated twice, once for the WARN line and once for the DEBUG one.
 * [detail] is for what is useful to diagnose but not safe to ship: an absolute path, a URL, a command, the reason of a
 * failure that has no exception. It is evaluated at DEBUG only. A list in [detail] is bounded with [forLog], a long text
 * with [cutForLog].
 *
 * [describe] lets a host add what it knows how to read without quoting (the service adds the HTTP status of a provider
 * error). It must give class names and numbers only, never a message.
 */
fun Logger.warnSafe(
    e: Throwable? = null,
    detail: () -> Any? = { null },
    describe: (Throwable) -> String = Throwable::safeDescription,
    message: () -> Any?,
) {
    if (isWarnEnabled) warn(withDescription(message(), e, describe))
    logDebugSide(e, detail, message)
}

/** [warnSafe] at INFO. */
fun Logger.infoSafe(
    e: Throwable? = null,
    detail: () -> Any? = { null },
    describe: (Throwable) -> String = Throwable::safeDescription,
    message: () -> Any?,
) {
    if (isInfoEnabled) info(withDescription(message(), e, describe))
    logDebugSide(e, detail, message)
}

/** [warnSafe] at ERROR. */
fun Logger.errorSafe(
    e: Throwable? = null,
    detail: () -> Any? = { null },
    describe: (Throwable) -> String = Throwable::safeDescription,
    message: () -> Any?,
) {
    if (isErrorEnabled) error(withDescription(message(), e, describe))
    logDebugSide(e, detail, message)
}

private fun withDescription(
    message: Any?,
    e: Throwable?,
    describe: (Throwable) -> String,
): String = if (e == null) "$message" else "$message (${describe(e)})"

private fun Logger.logDebugSide(
    e: Throwable?,
    detail: () -> Any?,
    message: () -> Any?,
) {
    if (!isDebugEnabled) return
    val extra = detail()
    if (e == null && extra == null) return
    val line = listOfNotNull(message()?.toString(), extra?.toString(), e?.message).joinToString(": ")
    if (e == null) debug(line) else debug(line, e)
}

/**
 * `Top` or `Top <- Root`: the class of this exception and, when it differs, the class of the root of its cause chain (an
 * `McpConnectionException <- TimeoutException` says more than either alone). The chain is followed over at most 10
 * throwables and a cause that points back to one already seen ends it. Class names only, never a message.
 */
fun Throwable.classWithRoot(): String {
    val top = this::class.simpleName ?: "Throwable"
    val root = rootCause().takeIf { it !== this }?.let { it::class.simpleName }?.takeIf { it != top }
    return root?.let { "$top <- $it" } ?: top
}

/**
 * What can be said of a failure without quoting it: [classWithRoot], then `at File.kt:line` of the first frame of our own
 * code (package `io.whozoss.agentos`) in its stack trace. Class names and numbers only, never a message: safe above DEBUG.
 */
fun Throwable.safeDescription(): String {
    val origin = stackTrace.firstOrNull { it.className.startsWith(OWN_PACKAGE) }
    return listOfNotNull(classWithRoot(), origin?.let { "at ${it.fileName}:${it.lineNumber}" }).joinToString(", ")
}

/** The last throwable of the cause chain of [this], within [MAX_CAUSE_DEPTH] throwables and without looping. */
private fun Throwable.rootCause(): Throwable {
    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable = this
    seen.add(current)
    while (seen.size < MAX_CAUSE_DEPTH) {
        val next = current.cause ?: break
        if (!seen.add(next)) break
        current = next
    }
    return current
}

/**
 * A list for a DEBUG line, bounded: `N item(s): a, b, c (+K more)`, showing the first [max] items. Files, tools and
 * warnings can be numerous and each item can be long: a log line must not grow with them.
 */
fun Collection<*>.forLog(max: Int = DEFAULT_LOGGED_ITEMS): String {
    require(max >= 0) { "max must not be negative, was $max" }
    val shown = take(max)
    return when {
        isEmpty() -> "0 item(s)"
        size > shown.size -> "$size item(s): ${shown.joinToString(", ")} (+${size - shown.size} more)"
        else -> "$size item(s): ${shown.joinToString(", ")}"
    }
}

/** [this] cut to [max] characters and followed by an ellipsis when it was longer, for a DEBUG line. */
fun String.cutForLog(max: Int = DEFAULT_LOGGED_CHARS): String {
    require(max >= 0) { "max must not be negative, was $max" }
    return if (length > max) take(max) + "\u2026" else this
}

/** What [urlForLog] gives for a text that is not a usable absolute URL. */
const val INVALID_URL_FOR_LOG = "(invalid url)"

/**
 * The single rule for a URL in a log line above DEBUG, shared by every module.
 *
 * A raw URL is not safe to ship: its path can name a tenant or an account, and its query, its fragment and its userinfo
 * carry credentials (`?token=...`, `user:password@`). Yet an operator diagnosing a connectivity problem needs the shape of
 * the address. The result keeps `scheme://host[:port]` as is, then the raw path, query (`?`) and fragment (`#`) in which
 * every letter and every digit is replaced by `x` and every other character (`/ ? & = # . - _ % ~ +` ...) is kept: the
 * length and the pattern stay visible, the content does not. The userinfo is always dropped.
 *
 * `https://user:pw@auth.example.com:8443/tenant-42/.well-known/oauth?token=s3cret#frag` gives
 * `https://auth.example.com:8443/xxxxxx-xx/.xxxx-xxxxx/xxxxx?xxxxx=xxxxxx#xxxx`.
 *
 * A text that does not parse, or has no scheme or no host, gives [INVALID_URL_FOR_LOG]: nothing of it is quoted.
 */
fun String.urlForLog(): String =
    try {
        val uri = java.net.URI(this)
        val scheme = uri.scheme
        val host = uri.host
        if (scheme.isNullOrEmpty() || host.isNullOrEmpty()) {
            INVALID_URL_FOR_LOG
        } else {
            val port = uri.port.takeIf { it >= 0 }?.let { ":$it" }.orEmpty()
            val path = uri.rawPath.orEmpty().maskedForLog()
            val query = uri.rawQuery?.let { "?" + it.maskedForLog() }.orEmpty()
            val fragment = uri.rawFragment?.let { "#" + it.maskedForLog() }.orEmpty()
            "$scheme://$host$port$path$query$fragment"
        }
    } catch (_: java.net.URISyntaxException) {
        INVALID_URL_FOR_LOG
    }

/** Every letter and digit of [this] replaced by `x`, every other character kept. */
private fun String.maskedForLog(): String = map { if (it.isLetterOrDigit()) 'x' else it }.joinToString("")
