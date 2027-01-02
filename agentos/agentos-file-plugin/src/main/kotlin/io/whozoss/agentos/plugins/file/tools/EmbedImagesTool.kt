package io.whozoss.agentos.plugins.file.tools

import io.whozoss.agentos.plugins.file.BoundaryPathResolver
import io.whozoss.agentos.plugins.file.SensitiveFilePatterns
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.logging.warnSafe
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.TimeoutCancellationException
import mu.KLogging
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID
import kotlin.io.path.pathString

/**
 * Make an HTML file self-contained: every `src` attribute that points, by relative path, to an image of
 * the same file scope is replaced by a `data:` URI.
 *
 * Why: the Files preview of the exchange renders HTML in a sandboxed `srcdoc` iframe that cannot load
 * relative resources, so an `<img src="logo.png">` would stay broken there. Only `src` attributes and
 * image files are handled (no CSS `url(...)`, no `srcset`). Every image path goes through the same
 * [BoundaryPathResolver] as any other tool, so traversal, symlink escapes and deny patterns still apply.
 */
class EmbedImagesTool(
    private val projectRoot: Path,
    private val configName: String? = null,
    private val denyPatterns: List<String> = SensitiveFilePatterns.DEFAULT_PATTERNS,
    private val scopeGuidance: String? = null,
) : StandardTool<EmbedImagesTool.Input> {
    companion object : KLogging() {
        private const val IO_TIMEOUT = 30L
        private const val MAX_HTML_BYTES = 20L * 1024 * 1024
        private const val MAX_IMAGE_BYTES = 5L * 1024 * 1024
        private const val MAX_TOTAL_EMBEDDED_BYTES = 20L * 1024 * 1024

        /** A reference is never echoed in full: the report goes back to the model context. */
        private const val MAX_LABEL_CHARS = 120
        private const val MAX_REPORT_LINES = 50
        private val HTML_EXTENSIONS = setOf("html", "htm")
        private val SRC_ATTRIBUTE = Regex("""(\ssrc\s*=\s*)(["'])(.*?)\2""", RegexOption.IGNORE_CASE)
        private val URL_SCHEME = Regex("""^[a-zA-Z][a-zA-Z0-9+.-]*:""")
        private val IMAGE_MIME_TYPES =
            mapOf(
                "png" to "image/png",
                "jpg" to "image/jpeg",
                "jpeg" to "image/jpeg",
                "gif" to "image/gif",
                "webp" to "image/webp",
                "svg" to "image/svg+xml",
                "bmp" to "image/bmp",
                "ico" to "image/x-icon",
            )
    }

    /** A refusal that must reach the agent as a failed tool result, with its own error type. */
    private class EmbedRefusedException(
        val errorType: String,
        message: String,
    ) : RuntimeException(message)

    override val name: String = if (configName != null) "${configName}__embedImages" else "FILES__embedImages"

    override val description: String =
        """
        Make an HTML file self-contained: every src attribute pointing by relative path to an image of this file scope is replaced by a data: URI, so the page shows its images anywhere, including the Files preview. Writes to output when given, otherwise in place.
        """.trimIndent().withScopeGuidance(scopeGuidance)

    override val version: String = "1.0.0"

    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.WRITE

    override val paramType: Class<Input> = Input::class.java

    // language=JSON
    override val inputSchema: String =
        """
        {
            "${'$'}schema": "https://json-schema.org/draft/2020-12/schema",
            "type": "object",
            "properties": {
                "path": {
                    "type": "string",
                    "description": "Relative path of the HTML file (.html or .htm)"
                },
                "output": {
                    "type": "string",
                    "description": "Optional relative path of a new HTML file to write instead of editing the file in place. Must not exist yet."
                }
            },
            "required": ["path"],
            "additionalProperties": false
        }
        """.trimIndent()

    data class Input(
        val path: String = "",
        val output: String? = null,
    )

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val params = input ?: Input()

        return try {
            val result = runIOWithTimeout(IO_TIMEOUT) { embed(params.path, params.output?.takeIf { it.isNotBlank() }) }
            ToolExecutionResult.success(result)
        } catch (e: TimeoutCancellationException) {
            ToolExecutionResult.error(
                "Operation timed out after $IO_TIMEOUT seconds",
                errorType = "TIMEOUT",
                errorMessage = e.message,
            )
        } catch (e: EmbedRefusedException) {
            ToolExecutionResult.error(
                e.message ?: "Embedding refused",
                errorType = e.errorType,
                errorMessage = e.message,
            )
        } catch (e: IllegalArgumentException) {
            ToolExecutionResult.error(
                e.message ?: "Invalid path",
                errorType = "INVALID_INPUT",
                errorMessage = e.message,
            )
        } catch (e: Exception) {
            ToolExecutionResult.error(
                "Error embedding images: ${e.message}",
                errorType = "EMBED_ERROR",
                errorMessage = e.message,
            )
        }
    }

    private fun embed(
        path: String,
        output: String?,
    ): String {
        val resolver = BoundaryPathResolver(projectRoot, denyPatterns)
        val root = resolver.resolve("")
        val htmlFile = resolver.resolve(path, createIntent = false)
        requireHtml(path)
        if (!Files.isRegularFile(htmlFile)) {
            throw EmbedRefusedException("INVALID_INPUT", "Only HTML files can be processed: $path")
        }
        if (Files.size(htmlFile) > MAX_HTML_BYTES) {
            throw EmbedRefusedException("TOO_LARGE", "HTML file is over ${MAX_HTML_BYTES / (1024 * 1024)} MB: $path")
        }

        val target =
            when (output) {
                null -> htmlFile
                else -> {
                    requireHtml(output)
                    resolver.resolve(output, createIntent = true).also {
                        if (Files.exists(it, LinkOption.NOFOLLOW_LINKS) && it != htmlFile) {
                            throw EmbedRefusedException(
                                "DESTINATION_EXISTS",
                                "Destination already exists: $output. Choose another output or omit it to edit in place.",
                            )
                        }
                    }
                }
            }

        val html = Files.readString(htmlFile, StandardCharsets.UTF_8)
        val htmlDirectory = root.relativize(htmlFile).parent
        val report = mutableListOf<String>()
        var embeddedCount = 0
        var skippedCount = 0
        var alreadyEmbeddedCount = 0
        var unlistedEmbedded = 0
        var unlistedSkipped = 0
        var totalBytes = 0L
        val rewritten = StringBuilder(html.length)
        var cursor = 0

        for (match in SRC_ATTRIBUTE.findAll(html)) {
            val prefix = match.groupValues[1]
            val quote = match.groupValues[2]
            val reference = match.groupValues[3]
            rewritten.append(html, cursor, match.range.first)
            cursor = match.range.last + 1

            val dataUri =
                when (val outcome = toDataUri(reference, htmlDirectory, root, resolver, MAX_TOTAL_EMBEDDED_BYTES - totalBytes)) {
                    is Outcome.Embedded -> {
                        embeddedCount++
                        totalBytes += outcome.size
                        if (report.size < MAX_REPORT_LINES) {
                            report += "embedded: ${label(reference)} (${(outcome.size + 1023) / 1024} KB)"
                        } else {
                            unlistedEmbedded++
                        }
                        outcome.dataUri
                    }

                    is Outcome.AlreadyEmbedded -> {
                        alreadyEmbeddedCount++
                        null
                    }

                    is Outcome.Skipped -> {
                        if (outcome.reason != null) {
                            skippedCount++
                            if (report.size < MAX_REPORT_LINES) {
                                report += "skipped: ${label(reference)} (${outcome.reason})"
                            } else {
                                unlistedSkipped++
                            }
                        }
                        null
                    }
                }
            rewritten.append(prefix).append(quote).append(dataUri ?: reference).append(quote)
        }
        rewritten.append(html, cursor, html.length)

        // Bounded report: at most MAX_REPORT_LINES labelled lines, then counters.
        val lines = report.toMutableList()
        val unlisted = unlistedEmbedded + unlistedSkipped
        if (unlisted > 0) {
            lines += "... and $unlisted more reference(s) not listed ($unlistedEmbedded embedded, $unlistedSkipped skipped)"
        }
        if (alreadyEmbeddedCount > 0) {
            lines += "already embedded: $alreadyEmbeddedCount data URI(s)"
        }

        if (embeddedCount == 0) {
            val message =
                when {
                    alreadyEmbeddedCount > 0 && skippedCount == 0 ->
                        "Nothing to embed, nothing written: every image is already embedded ($alreadyEmbeddedCount data URI(s))"

                    lines.isEmpty() -> "Nothing to embed, nothing written:\nno src attribute found"

                    else -> "Nothing to embed, nothing written:\n${lines.joinToString("\n")}"
                }
            throw EmbedRefusedException("NOTHING_TO_EMBED", message)
        }

        writeAtomically(target, rewritten.toString())
        return (lines + "Wrote ${output ?: path}").joinToString("\n")
    }

    /**
     * Short, single-line, bounded form of a `src` value, safe to send back to the model: an existing
     * `data:` URI only shows its size, any other value is cut to [MAX_LABEL_CHARS] characters.
     */
    private fun label(reference: String): String {
        val trimmed = reference.trim()
        if (trimmed.startsWith("data:", ignoreCase = true)) {
            return "data URI (${(trimmed.length + 1023) / 1024} KB)"
        }
        val cleaned = trimmed.map { if (it.isISOControl()) ' ' else it }.joinToString("")
        if (cleaned.length <= MAX_LABEL_CHARS) return cleaned
        var end = MAX_LABEL_CHARS
        if (Character.isHighSurrogate(cleaned[end - 1])) end--
        return cleaned.substring(0, end) + "…"
    }

    private fun requireHtml(path: String) {
        if (path.substringAfterLast('.', "").lowercase() !in HTML_EXTENSIONS) {
            throw EmbedRefusedException("INVALID_INPUT", "Only .html or .htm files are supported: $path")
        }
    }

    private sealed interface Outcome {
        class Embedded(
            val dataUri: String,
            val size: Long,
        ) : Outcome

        /** A `src` that already holds a `data:` URI: kept as is, only counted. */
        object AlreadyEmbedded : Outcome

        /** [reason] is null for a reference that is not worth reporting (an empty attribute). */
        class Skipped(
            val reason: String?,
        ) : Outcome
    }

    private fun toDataUri(
        reference: String,
        htmlDirectory: Path?,
        root: Path,
        resolver: BoundaryPathResolver,
        remainingBytes: Long,
    ): Outcome {
        val candidate = reference.trim().substringBefore('#').substringBefore('?')
        return when {
            reference.isBlank() -> Outcome.Skipped(null)
            reference.trim().startsWith("data:", ignoreCase = true) -> Outcome.AlreadyEmbedded
            URL_SCHEME.containsMatchIn(reference.trim()) || reference.trim().startsWith("/") ->
                Outcome.Skipped("not a local file")
            candidate.isEmpty() -> Outcome.Skipped("not a local file")
            else -> localImageToDataUri(candidate, htmlDirectory, root, resolver, remainingBytes)
        }
    }

    private fun localImageToDataUri(
        candidate: String,
        htmlDirectory: Path?,
        root: Path,
        resolver: BoundaryPathResolver,
        remainingBytes: Long,
    ): Outcome {
        val mime = IMAGE_MIME_TYPES[candidate.substringAfterLast('.', "").lowercase()]
        return when (mime) {
            null -> Outcome.Skipped("not an image")
            else ->
                try {
                    // '+' is a literal plus in a path, unlike in a form: protect it from the decoder.
                    val decoded = URLDecoder.decode(candidate.replace("+", "%2B"), StandardCharsets.UTF_8)
                    val relative = (htmlDirectory?.resolve(decoded) ?: Path.of(decoded)).normalize()
                    val image = resolver.resolve(relative.pathString, createIntent = false)
                    val size = if (Files.isRegularFile(image)) Files.size(image) else -1L
                    when {
                        size < 0 -> Outcome.Skipped("not a file")
                        size > MAX_IMAGE_BYTES -> Outcome.Skipped("over ${MAX_IMAGE_BYTES / (1024 * 1024)} MB")
                        size > remainingBytes -> Outcome.Skipped("total size limit reached")
                        else -> {
                            val bytes = Files.readAllBytes(image)
                            Outcome.Embedded("data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}", bytes.size.toLong())
                        }
                    }
                } catch (e: IllegalArgumentException) {
                    Outcome.Skipped((e.message?.substringBefore(':') ?: "invalid path").take(MAX_LABEL_CHARS))
                }
        }
    }

    private fun writeAtomically(
        target: Path,
        content: String,
    ) {
        val tmpPath = target.resolveSibling("${target.fileName}.${ProcessHandle.current().pid()}.${UUID.randomUUID()}.tmp")
        try {
            target.parent?.let { Files.createDirectories(it) }
            Files.writeString(tmpPath, content, StandardCharsets.UTF_8)
            Files.move(tmpPath, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            try {
                Files.deleteIfExists(tmpPath)
            } catch (e: Exception) {
                logger.warnSafe(e, detail = { tmpPath.fileName }) { "Failed to clean up a temp file" }
            }
        }
    }
}
