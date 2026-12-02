package io.whozoss.agentos.plugins.file.tools

import io.whozoss.agentos.plugins.file.BoundaryPathResolver
import io.whozoss.agentos.plugins.file.SensitiveFilePatterns
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.TimeoutCancellationException
import mu.KLogging
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.name
import kotlin.io.path.pathString

/**
 * Search files by name and/or content.
 *
 * - With `fileContent`: returns each matching line as `path:line:text`, sorted by path then line, at most
 *   [MAX_MATCHES] lines of at most [MAX_MATCH_LINE_CHARS] characters. The model gets where the text is, and reads
 *   around it with [ReadFileTool] and its `startLine`, instead of receiving whole files.
 * - With `fileName` only: returns the matching paths, sorted, at most [MAX_PATHS].
 *
 * Past either cap, a `[truncated]` notice gives the totals and how to narrow the search.
 *
 * Content search uses ripgrep when available and falls back to Java NIO, with the same output. ripgrep skips hidden
 * and git-ignored files, the fallback does not.
 *
 * @param ripgrep the ripgrep executable, or null to always use the NIO search (for tests).
 */
class SearchFilesTool(
    private val projectRoot: Path,
    private val configName: String? = null,
    private val denyPatterns: List<String> = SensitiveFilePatterns.DEFAULT_PATTERNS,
    private val ripgrep: String? = "rg",
) : StandardTool<SearchFilesTool.Input> {
    companion object : KLogging() {
        private const val IO_TIMEOUT = 30L

        /** Matching lines of one call: where they are, not the files around them. */
        const val MAX_MATCHES = 100

        /** Paths of one name search. */
        const val MAX_PATHS = 200

        /** Characters kept of a matching line: enough to recognise it, the rest is for readFile. */
        const val MAX_MATCH_LINE_CHARS = 300

        private const val NO_MATCH = "No matching files found."

        /** Orders paths as `rg --sort path` does: directory by directory, then by name. */
        private val BY_PATH: Comparator<String> =
            Comparator { a, b ->
                val left = a.split('/')
                val right = b.split('/')
                left.zip(right).firstOrNull { (x, y) -> x != y }?.let { (x, y) -> x.compareTo(y) }
                    ?: left.size.compareTo(right.size)
            }
    }

    override val name: String = if (configName != null) "${configName}__searchFiles" else "FILES__searchFiles"

    override val description: String =
        """
        Search files by name and/or content. At least one of fileName or fileContent must be provided; with both,
        only the files whose name matches fileName are searched for fileContent.
        With fileContent: returns each matching line as "path:line:text" (literal text, case-insensitive), sorted by
        path, at most $MAX_MATCHES lines. Read the code around a match with readFile and its startLine.
        With fileName only: returns the matching paths, at most $MAX_PATHS.
        When results are cut, a [truncated] notice gives the totals: narrow the search with path, fileTypes,
        fileName or a more specific fileContent.
        """.trimIndent()

    override val version: String = "1.1.0"

    override val paramType: Class<Input> = Input::class.java

    // language=JSON
    override val inputSchema: String =
        """
        {
            "${'$'}schema": "https://json-schema.org/draft/2020-12/schema",
            "type": "object",
            "properties": {
                "fileName": {
                    "type": "string",
                    "description": "Partial file name or pattern to match against file names (e.g. \"config\", \"user.service\")"
                },
                "fileContent": {
                    "type": "string",
                    "description": "Text to search for inside file contents"
                },
                "path": {
                    "type": "string",
                    "description": "Optional relative path to restrict the search scope (e.g. \"src\", \"src/components\")"
                },
                "fileTypes": {
                    "type": "array",
                    "items": { "type": "string" },
                    "description": "Optional array of file extensions to restrict content search (e.g. [\"ts\", \"json\"])"
                }
            },
            "additionalProperties": false
        }
        """.trimIndent()

    data class Input(
        val fileName: String? = null,
        val fileContent: String? = null,
        val path: String? = null,
        val fileTypes: List<String>? = null,
    )

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val params = input ?: Input()

        return try {
            if (params.fileName.isNullOrBlank() && params.fileContent.isNullOrBlank()) {
                return ToolExecutionResult.error(
                    "At least one of fileName or fileContent must be provided",
                    errorType = "INVALID_INPUT",
                )
            }

            val result = runIOWithTimeout(IO_TIMEOUT) { searchFiles(params) }
            ToolExecutionResult.success(result)
        } catch (e: TimeoutCancellationException) {
            ToolExecutionResult.error(
                "Search timed out after ${IO_TIMEOUT} seconds",
                errorType = "TIMEOUT",
                errorMessage = e.message,
            )
        } catch (e: IllegalArgumentException) {
            ToolExecutionResult.error(
                e.message ?: "Invalid search parameters",
                errorType = "INVALID_INPUT",
                errorMessage = e.message,
            )
        } catch (e: Exception) {
            ToolExecutionResult.error(
                "Error searching files: ${e.message}",
                errorType = "SEARCH_ERROR",
                errorMessage = e.message,
            )
        }
    }

    private fun searchFiles(params: Input): String {
        val resolver = BoundaryPathResolver(projectRoot, denyPatterns)
        val searchRoot = resolver.resolve(params.path?.takeUnless { it.isBlank() }.orEmpty(), createIntent = false)
        val pattern = params.fileContent?.takeUnless { it.isBlank() }

        if (pattern == null) return pathList(candidates(searchRoot, params, resolver))

        val matches = MatchSink()
        if (!searchWithRipgrep(searchRoot, params, pattern, resolver, matches)) {
            matches.clear()
            candidates(searchRoot, params, resolver).forEach { (file, relPath) ->
                val content =
                    try {
                        Files.readString(file)
                    } catch (e: Exception) {
                        logger.debug { "Skipping unreadable file $relPath: ${e.message}" }
                        return@forEach // Binary or unreadable
                    }
                matchingLines(content, pattern).forEach { (line, text) -> matches.add(relPath, line, text) }
            }
        }
        return matches.render()
    }

    /**
     * Feeds [matches] with ripgrep's matching lines.
     *
     * @return false when ripgrep cannot run or fails, so that the caller falls back to NIO.
     */
    private fun searchWithRipgrep(
        searchRoot: Path,
        params: Input,
        pattern: String,
        resolver: BoundaryPathResolver,
        matches: MatchSink,
    ): Boolean {
        val executable = ripgrep ?: return false
        // A line break cannot match a single line, ripgrep refuses it: the NIO search handles it.
        if (pattern.contains('\u0000') || pattern.startsWith("-") || pattern.length > 1000 ||
            pattern.contains('\n') || pattern.contains('\r')
        ) {
            logger.debug { "Ripgrep skipped: pattern sanitization failed" }
            return false
        }

        val command =
            buildList {
                add(executable)
                // The path is followed by a NUL instead of ':', so that a ':' in a file name cannot shift the line.
                add("--null")
                add("--no-heading")
                add("--with-filename")
                add("--line-number")
                add("--sort=path")
                add("--max-columns=1000")
                add("--max-columns-preview")
                add("--fixed-strings")
                add("--ignore-case")
                add("--color=never")
                params.fileName?.takeUnless { it.isBlank() }?.let {
                    add("--iglob")
                    add("*$it*")
                }
                params.fileTypes?.forEach { ext ->
                    add("--glob")
                    add("*.$ext")
                }
                add("--")
                add(pattern)
                add(searchRoot.pathString)
            }

        var process: Process? = null
        return try {
            val started = ProcessBuilder(command).start()
            process = started

            // Anti-deadlock pattern: read stdout asynchronously
            val stdout =
                CompletableFuture.supplyAsync {
                    // Checking only the leaf would expose nested .git/config and symlinks to denied files or outside
                    // the scope: every file ripgrep reports is resolved, once.
                    var lastFile: String? = null
                    var lastRelPath: String? = null
                    started.inputStream.bufferedReader().useLines { lines ->
                        lines.forEach { output ->
                            val separator = output.indexOf('\u0000')
                            if (separator < 0) return@forEach
                            val file = output.substring(0, separator)
                            val rest = output.substring(separator + 1)
                            val colon = rest.indexOf(':')
                            val line = rest.substring(0, colon.coerceAtLeast(0)).toIntOrNull() ?: return@forEach
                            if (file != lastFile) {
                                lastFile = file
                                lastRelPath = resolveAllowed(Path.of(file), resolver)?.let { relativePath(Path.of(file)) }
                            }
                            lastRelPath?.let { matches.add(it, line, rest.substring(colon + 1)) }
                        }
                    }
                }

            val completed = started.waitFor(IO_TIMEOUT, TimeUnit.SECONDS)
            if (!completed) {
                started.destroyForcibly()
                throw TimeoutException("Ripgrep timeout after ${IO_TIMEOUT}s")
            }
            stdout.get(IO_TIMEOUT, TimeUnit.SECONDS)

            if (started.exitValue() == 0 || started.exitValue() == 1) {
                true
            } else {
                logger.warn { "Ripgrep exit code ${started.exitValue()}, falling back to NIO" }
                false
            }
        } catch (e: Exception) {
            logger.info { "Ripgrep not available (${e.message}), falling back to NIO" }
            false
        } finally {
            process?.destroyForcibly()
        }
    }

    /** The allowed files under [searchRoot] that match the name and type filters, sorted by relative path. */
    private fun candidates(
        searchRoot: Path,
        params: Input,
        resolver: BoundaryPathResolver,
    ): List<Pair<Path, String>> {
        val fileName = params.fileName?.takeUnless { it.isBlank() }
        val results = mutableListOf<Pair<Path, String>>()

        Files.walk(searchRoot, 20).use { stream ->
            stream.forEach { path ->
                if (!Files.isRegularFile(path)) return@forEach

                // Filter by fileName
                if (fileName != null && !path.name.contains(fileName, ignoreCase = true)) {
                    return@forEach
                }

                // Filter by fileType
                if (params.fileTypes != null) {
                    val ext = path.name.substringAfterLast('.', "")
                    if (!params.fileTypes.contains(ext)) return@forEach
                }

                // Validate parents and symlink targets before reading a candidate.
                val allowed = resolveAllowed(path, resolver) ?: return@forEach
                results.add(allowed to relativePath(path))
            }
        }

        return results.sortedWith(compareBy(BY_PATH) { it.second })
    }

    private fun resolveAllowed(
        file: Path,
        resolver: BoundaryPathResolver,
    ): Path? =
        try {
            resolver.resolve(projectRoot.toRealPath().relativize(file).pathString, createIntent = false)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun relativePath(file: Path): String = projectRoot.toRealPath().relativize(file).pathString

    private fun pathList(files: List<Pair<Path, String>>): String {
        if (files.isEmpty()) return NO_MATCH
        val shown = files.take(MAX_PATHS).joinToString("\n") { it.second }
        return if (files.size <= MAX_PATHS) {
            shown
        } else {
            "$shown\n[truncated] ${files.size} matching files; the first $MAX_PATHS are shown. " +
                "Narrow the search with path, fileTypes or a more specific fileName."
        }
    }

    /**
     * The lines where [pattern] starts, 1-based, each once, case-insensitive. A pattern spanning several lines is
     * reported on the line where it starts.
     */
    private fun matchingLines(
        content: String,
        pattern: String,
    ): List<Pair<Int, String>> {
        val lines = mutableListOf<Pair<Int, String>>()
        var lineNumber = 1
        var counted = 0
        var from = 0
        while (true) {
            val at = content.indexOf(pattern, from, ignoreCase = true)
            if (at < 0) break
            for (i in counted until at) if (content[i] == '\n') lineNumber++
            val lineStart = content.lastIndexOf('\n', at - 1) + 1
            val lineEnd = content.indexOf('\n', at).let { if (it < 0) content.length else it }
            lines += lineNumber to content.substring(lineStart, lineEnd)
            // Any other match starting on this line reports the same line.
            counted = lineEnd
            from = lineEnd + 1
            if (from >= content.length) break
        }
        return lines
    }

    /** Keeps the first [MAX_MATCHES] matching lines and counts all of them, in the order they are added. */
    private class MatchSink {
        private val shown = mutableListOf<String>()
        private var total = 0
        private var files = 0
        private var lastPath: String? = null

        fun add(
            path: String,
            line: Int,
            text: String,
        ) {
            total++
            if (path != lastPath) {
                files++
                lastPath = path
            }
            if (shown.size < MAX_MATCHES) shown += "$path:$line:${display(text)}"
        }

        fun clear() {
            shown.clear()
            total = 0
            files = 0
            lastPath = null
        }

        fun render(): String =
            when {
                total == 0 -> NO_MATCH
                total == shown.size -> shown.joinToString("\n")
                else ->
                    shown.joinToString("\n") +
                        "\n[truncated] $total matching lines in $files files; the first ${shown.size} are shown. " +
                        "Narrow the search with path, fileTypes, fileName or a more specific fileContent."
            }

        private fun display(text: String): String {
            val line = text.removeSuffix("\r")
            return if (line.length > MAX_MATCH_LINE_CHARS) line.clampedToLength(MAX_MATCH_LINE_CHARS) + "…" else line
        }
    }
}
