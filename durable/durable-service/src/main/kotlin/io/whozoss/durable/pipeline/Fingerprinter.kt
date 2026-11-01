package io.whozoss.durable.pipeline

import io.whozoss.durable.datadog.LogEvent
import java.security.MessageDigest

/** Stable identity of a group of events. */
data class Fingerprint(
    val value: String,
    val service: String?,
    val errorType: String?,
    val pattern: String,
    val frames: List<String>,
)

/**
 * Computes the fingerprint of an event, in code: service + error type + normalized message + the
 * top application stack frames (without line numbers). An Error Tracking issue id, when present,
 * wins: Datadog already grouped those events.
 */
object Fingerprinter {
    private const val MAX_PATTERN = 300
    private const val MAX_FRAMES = 3

    private val NORMALIZERS: List<Pair<Regex, String>> = listOf(
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}") to "<uuid>",
        Regex("\\b\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}(:\\d{2}(\\.\\d+)?)?(Z|[+-]\\d{2}:?\\d{2})?") to "<ts>",
        Regex("\\b0x[0-9a-fA-F]+\\b") to "<hex>",
        Regex("\\b[0-9a-fA-F]{12,}\\b") to "<hex>",
        Regex("\"[^\"]{1,200}\"") to "\"<str>\"",
        Regex("'[^']{1,200}'") to "'<str>'",
        Regex("\\b\\d+(\\.\\d+)?\\b") to "<n>",
        Regex("\\s+") to " ",
    )

    private val FRAME = Regex("^\\s*at\\s+([\\w.$<>]+)\\(", RegexOption.MULTILINE)
    private val PY_FRAME = Regex("File \"([^\"]+)\", line \\d+, in (\\w+)")
    private val LIBRARY_PREFIXES = listOf("java.", "javax.", "jdk.", "sun.", "kotlin.", "org.springframework.", "io.netty.")

    fun normalize(message: String): String {
        val firstLine = message.lineSequence().firstOrNull().orEmpty()
        // Identifiers and timestamps first: the scrubber would otherwise read an all-digit UUID as a card number.
        val (identity, rest) = NORMALIZERS.partition { it.second == "<uuid>" || it.second == "<ts>" }
        val withIds = identity.fold(firstLine) { acc, (regex, rep) -> regex.replace(acc, rep) }
        return rest.fold(Scrubber.scrub(withIds)) { acc, (regex, rep) -> regex.replace(acc, rep) }.trim().take(MAX_PATTERN)
    }

    fun topFrames(stack: String?): List<String> {
        if (stack.isNullOrBlank()) return emptyList()
        val jvm = FRAME.findAll(stack).map { it.groupValues[1] }.toList()
        val frames = jvm.ifEmpty { PY_FRAME.findAll(stack).map { "${it.groupValues[1]}:${it.groupValues[2]}" }.toList() }
        val application = frames.filterNot { frame -> LIBRARY_PREFIXES.any(frame::startsWith) }
        return application.ifEmpty { frames }.take(MAX_FRAMES)
    }

    fun of(event: LogEvent): Fingerprint {
        val pattern = normalize(event.errorMessage ?: event.message)
        val frames = topFrames(event.errorStack)
        val key = event.issueId?.let { "issue:$it" }
            ?: listOf(event.service.orEmpty(), event.errorKind.orEmpty(), pattern, frames.joinToString("|")).joinToString("\u0000")
        return Fingerprint(
            value = sha256(key).take(20),
            service = event.service,
            errorType = event.errorKind,
            pattern = pattern,
            frames = frames,
        )
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
