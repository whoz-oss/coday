package io.whozoss.agentos.plugins.file.tools

import io.whozoss.agentos.plugins.file.BoundaryPathResolver
import io.whozoss.agentos.plugins.file.SensitiveFilePatterns
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.TimeoutCancellationException
import java.nio.charset.MalformedInputException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.fileSize

/**
 * Read a text file, one window of numbered lines per call.
 *
 * Each line comes prefixed with its 1-based number and a tab, so that the model can quote `path:line` and come
 * back to a precise place. A call returns at most [MAX_LINES] lines and about [MAX_OUTPUT_CHARS] characters.
 * Lines are split on `\n` only: a `\r` stays at the end of its line, so the text after the tab is exactly the
 * file's and can be used as is in a patch.
 *
 * - When the window holds several lines, a line longer than [MAX_LINE_CHARS] is cut, and its marker says how to
 *   read it whole: a window of that one line keeps it up to [MAX_OUTPUT_CHARS]. A one-line file (a JSON export,
 *   a minified bundle) is read whole in one call up to that budget. Past it, `startChar` reads the line in parts
 *   of [MAX_OUTPUT_CHARS], each marker giving the next one, so that no part of a file is out of reach.
 * - When the cap or the budget stops the window before the end of the file, a `[truncated]` notice gives the next
 *   `startLine`. When the requested `lineCount` stops it, a plain `[lines a-b of n]` line says where the window
 *   is, without inviting the model to read on.
 *
 * Text files only (UTF-8). Binary files return "[binary or unreadable file]".
 * For images and PDFs use [ReadAsImageTool]; for Word (.docx) use [ReadDocumentTool];
 * for Excel spreadsheets use [ReadSpreadsheetTool].
 */
class ReadFileTool(
    private val projectRoot: Path,
    private val configName: String? = null,
    private val readMaxSizeBytes: Long = DEFAULT_READ_MAX_SIZE,
    private val denyPatterns: List<String> = SensitiveFilePatterns.DEFAULT_PATTERNS,
) : StandardTool<ReadFileTool.Input> {
    companion object {
        private const val IO_TIMEOUT = 30L
        private const val DEFAULT_READ_MAX_SIZE = 10L * 1024 * 1024 // 10 MB

        /** Lines of one call, the usual default window of coding agents' read tools. */
        const val MAX_LINES = 2000

        /** Characters of one call, the budget of [ReadDocumentTool] and [ReadSpreadsheetTool]. */
        const val MAX_OUTPUT_CHARS = 100_000

        /** Characters kept of one line among several: a minified line would otherwise fill the whole budget. */
        const val MAX_LINE_CHARS = 2000

        private const val BINARY = "[binary or unreadable file]"
        private const val EMPTY = "[empty file]"
    }

    override val name: String = if (configName != null) "${configName}__readFile" else "FILES__readFile"

    override val description: String =
        """
        Read a text file. Each line comes prefixed with its number and a tab ("12<tab>..."): the prefix is not part
        of the file, leave it out of any edit. At most $MAX_LINES lines or ~$MAX_OUTPUT_CHARS characters per call: pass
        "startLine" and "lineCount" to read another part, as instructed by the [truncated] notice. Among several
        lines, one longer than $MAX_LINE_CHARS characters is cut: read it alone (lineCount 1), and past
        $MAX_OUTPUT_CHARS characters in parts with "startChar", as its marker says.
        When you know which part you need, read only that part.
        To find where something is, use searchFiles first.
        Text files only (UTF-8). For images and PDFs use readAsImage; for Word (.docx) use
        readDocument; for Excel spreadsheets (.xlsx) use readSpreadsheet.
        """.trimIndent()

    override val version: String = "1.1.0"

    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ

    override val paramType: Class<Input> = Input::class.java

    // language=JSON
    override val inputSchema: String =
        """
        {
            "${'$'}schema": "https://json-schema.org/draft/2020-12/schema",
            "type": "object",
            "properties": {
                "filePath": {
                    "type": "string",
                    "description": "Relative file path (e.g. \"src/main.ts\", \"README.md\")"
                },
                "startLine": {
                    "type": "integer",
                    "minimum": 1,
                    "description": "1-based number of the first line to read. Default 1."
                },
                "lineCount": {
                    "type": "integer",
                    "minimum": 1,
                    "description": "Number of lines to read, at most $MAX_LINES. Default: up to $MAX_LINES."
                },
                "startChar": {
                    "type": "integer",
                    "minimum": 1,
                    "description": "1-based character of line startLine to read from, that line only. Default 1."
                }
            },
            "required": ["filePath"],
            "additionalProperties": false
        }
        """.trimIndent()

    data class Input(
        val filePath: String = "",
        val startLine: Int? = null,
        val lineCount: Int? = null,
        val startChar: Int? = null,
    )

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val params = input ?: Input()

        return try {
            require(params.startLine == null || params.startLine >= 1) {
                "\"startLine\" must be at least 1 (got ${params.startLine})."
            }
            require(params.lineCount == null || params.lineCount >= 1) {
                "\"lineCount\" must be at least 1 (got ${params.lineCount})."
            }
            require(params.startChar == null || params.startChar >= 1) {
                "\"startChar\" must be at least 1 (got ${params.startChar})."
            }
            require(params.startChar == null || params.lineCount == null || params.lineCount == 1) {
                "\"startChar\" reads one line: pass lineCount 1 or leave it out."
            }
            val content = runIOWithTimeout(IO_TIMEOUT) { readFile(params) }
            ToolExecutionResult.success(content)
        } catch (e: TimeoutCancellationException) {
            ToolExecutionResult.error(
                "Operation timed out after ${IO_TIMEOUT} seconds",
                errorType = "TIMEOUT",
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
                "Error reading file: ${e.message}",
                errorType = "READ_ERROR",
                errorMessage = e.message,
            )
        }
    }

    private fun readFile(params: Input): String {
        val resolver = BoundaryPathResolver(projectRoot, denyPatterns)
        val resolved = resolver.resolve(params.filePath, createIntent = false)

        // Check file size
        val size = resolved.fileSize()
        if (size > readMaxSizeBytes) {
            throw IllegalArgumentException(
                "File exceeds maximum size of ${readMaxSizeBytes / 1024 / 1024} MB: ${params.filePath}",
            )
        }

        // Try to read as UTF-8 text
        val content =
            try {
                Files.readString(resolved, StandardCharsets.UTF_8)
            } catch (e: MalformedInputException) {
                return BINARY
            }
        val startLine = params.startLine ?: 1
        if (params.startChar != null) return lineSlice(content, params.filePath, startLine, params.startChar)
        return numberedWindow(
            content = content,
            filePath = params.filePath,
            startLine = startLine,
            lineCount = minOf(params.lineCount ?: MAX_LINES, MAX_LINES),
            requestedCount = params.lineCount?.takeIf { it <= MAX_LINES },
        )
    }

    /**
     * The lines of [content]: a final "\n" ends the last line, it does not start a new one. A byte order mark is
     * left out, as ripgrep does, so that a position searchFiles gives on line 1 is the startChar to read it.
     */
    private fun linesOf(content: String): List<String> {
        val text = content.removePrefix("\uFEFF")
        return if (text.isEmpty()) emptyList() else text.removeSuffix("\n").split('\n')
    }

    /**
     * Up to [MAX_OUTPUT_CHARS] characters of line [startLine], from its character [startChar] (1-based), numbered
     * like a window. A leading `…` says the slice does not start the line, the marker after it how to read on.
     */
    private fun lineSlice(
        content: String,
        filePath: String,
        startLine: Int,
        startChar: Int,
    ): String {
        val lines = linesOf(content)
        if (lines.isEmpty() && startLine == 1 && startChar == 1) return EMPTY
        require(startLine <= lines.size) { "startLine $startLine out of range: $filePath has ${lines.size} line(s)." }
        val line = lines[startLine - 1]
        // The default startChar reads any line, an empty one included.
        require(startChar == 1 || startChar <= line.length) {
            "startChar $startChar past the end of line $startLine of $filePath (${line.length} characters)."
        }
        // Never start on the second half of a surrogate pair: the slice then begins one character earlier.
        var from = startChar - 1
        if (from > 0 && line[from].isLowSurrogate()) from--
        val slice = line.substring(from).clampedToLength(MAX_OUTPUT_CHARS)
        val end = from + slice.length
        val lead = if (from > 0) "…" else ""
        val rest =
            if (end < line.length) {
                "…[line truncated, ${line.length} characters: startLine=$startLine startChar=${end + 1} reads on]"
            } else {
                ""
            }
        return "$startLine\t$lead$slice$rest"
    }

    /**
     * Lines [startLine] to [startLine] + [lineCount] - 1 of [content], numbered. [requestedCount] is the `lineCount`
     * the caller gave, when it is the one that bounds the window.
     */
    private fun numberedWindow(
        content: String,
        filePath: String,
        startLine: Int,
        lineCount: Int,
        requestedCount: Int?,
    ): String {
        val lines = linesOf(content)
        if (lines.isEmpty() && startLine == 1) return EMPTY
        require(startLine <= lines.size) { "startLine $startLine out of range: $filePath has ${lines.size} line(s)." }

        val out = StringBuilder()
        val lastWanted = minOf(lines.size, startLine - 1 + lineCount)
        // A window of one line keeps it up to the whole budget: that is how the model reads a line cut elsewhere.
        val lineLimit = if (lastWanted == startLine) MAX_OUTPUT_CHARS else MAX_LINE_CHARS
        var next = startLine
        while (next <= lastWanted) {
            val line = lines[next - 1]
            val entry = "$next\t${shown(line, next, lineLimit)}"
            if (out.isNotEmpty() && out.length + 1 + entry.length > MAX_OUTPUT_CHARS) break
            if (out.isNotEmpty()) out.append('\n')
            out.append(entry)
            next++
        }
        val lastShown = next - 1
        when {
            lastShown == lines.size -> Unit
            requestedCount != null && lastShown == lastWanted ->
                out.append("\n[lines $startLine-$lastShown of ${lines.size}]")
            else ->
                out.append(
                    "\n[truncated] lines $startLine-$lastShown of ${lines.size} shown; " +
                        "call again with startLine=${lastShown + 1} to continue.",
                )
        }
        return out.toString()
    }

    /** [line] cut to [limit] characters, with a marker giving its length and how to read on. */
    private fun shown(
        line: String,
        number: Int,
        limit: Int,
    ): String {
        if (line.length <= limit) return line
        val kept = line.clampedToLength(limit)
        return kept +
            when {
                limit < MAX_OUTPUT_CHARS && line.length <= MAX_OUTPUT_CHARS ->
                    "…[line truncated, ${line.length} characters: startLine=$number lineCount=1 reads it whole]"
                limit < MAX_OUTPUT_CHARS ->
                    "…[line truncated, ${line.length} characters: startLine=$number lineCount=1 reads it in parts]"
                else -> {
                    val next = kept.length + 1
                    "…[line truncated, ${line.length} characters: startLine=$number startChar=$next reads on]"
                }
            }
    }
}
