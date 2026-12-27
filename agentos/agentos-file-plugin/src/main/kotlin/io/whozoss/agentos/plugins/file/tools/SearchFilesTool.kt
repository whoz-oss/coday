package io.whozoss.agentos.plugins.file.tools

import io.whozoss.agentos.plugins.file.BoundaryPathResolver
import io.whozoss.agentos.plugins.file.SensitiveFilePatterns
import io.whozoss.agentos.sdk.logging.infoSafe
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.TimeoutCancellationException
import mu.KLogging
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileVisitOption
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.name
import kotlin.io.path.pathString

/**
 * Search files by name and/or content.
 *
 * - With `fileContent`: returns each matching line as `path:line:text`, sorted by path then line, at most
 *   [MAX_MATCHES] lines of at most [MAX_MATCH_LINE_CHARS] characters. A longer line is cut around the match,
 *   then followed by its length and the match's position, for [ReadFileTool]'s `startChar` to go straight there.
 *   The model gets where the text is, and reads around it with [ReadFileTool] and its `startLine`, instead of
 *   receiving whole files. Past the cap, the files whose lines are not all shown are listed with their count, so
 *   that one file with many matches cannot hide the others.
 * - With `fileName` only: returns the matching paths, sorted, at most [MAX_PATHS]. Paths under a hidden directory or
 *   `node_modules` come after the others.
 *
 * Past either cap, a `[truncated]` notice gives the totals, the `offset` that shows the next results, and how to
 * narrow the search instead.
 *
 * Content search uses ripgrep when available and falls back to Java NIO, with the same output. Both leave out hidden
 * files and directories and `node_modules`. ripgrep also skips git-ignored files, the fallback does not.
 *
 * @param ripgrep the ripgrep executable, or null to always use the NIO search (for tests).
 * @param ripgrepTimeoutSeconds how long ripgrep may run: past it, the search times out, with no fallback.
 * @param readMaxSizeBytes the largest file read whole, the `readMaxSizeMb` of [ReadFileTool]: to recover a line
 *   ripgrep cut, and by the NIO search, which skips larger files.
 */
class SearchFilesTool(
    private val projectRoot: Path,
    private val configName: String? = null,
    private val denyPatterns: List<String> = SensitiveFilePatterns.DEFAULT_PATTERNS,
    private val ripgrep: String? = "rg",
    private val readMaxSizeBytes: Long = DEFAULT_READ_MAX_SIZE,
    private val ripgrepTimeoutSeconds: Long = RIPGREP_TIMEOUT,
) : StandardTool<SearchFilesTool.Input> {
    /**
     * ripgrep ran out of time. Not a reason to fall back to the NIO search, which would read the same tree slower and
     * after the call's own timeout, for a result nobody receives.
     */
    private class RipgrepTimeout : RuntimeException()

    companion object : KLogging() {
        private const val IO_TIMEOUT = 30L

        /** Under [IO_TIMEOUT], so that ripgrep's own timeout, with its hint, is the one the model gets. */
        private const val RIPGREP_TIMEOUT = 25L

        /** Matching lines of one call: where they are, not the files around them. */
        const val MAX_MATCHES = 100

        /** Paths of one name search, and files listed past [MAX_MATCHES]. */
        const val MAX_PATHS = 200

        /** Characters kept of a matching line: enough to recognise it, the rest is for readFile. */
        const val MAX_MATCH_LINE_CHARS = 300

        /** Characters kept before the match when a long line is cut around it. */
        private const val MATCH_LEAD_CHARS = 100

        /** What ripgrep prints instead of the end of a line past `--max-columns`. */
        private const val RIPGREP_OMITTED = " [... omitted end of long line]"

        /** Columns of a line ripgrep prints: past them, the line is read again from its file. */
        private const val RIPGREP_COLUMNS = 10_000

        /** The largest file read whole by default, as [ReadFileTool]. */
        const val DEFAULT_READ_MAX_SIZE = 10L * 1024 * 1024

        /** The largest offset: past it, a search is too broad to page through, and is better narrowed. */
        const val MAX_OFFSET = 10_000

        /** A byte order mark: ripgrep drops it from the first line, and so does every read of this plugin. */
        private const val BOM = "\uFEFF"

        /** Directories left out of a content search and ranked last in a name search, besides the hidden ones. */
        private val DEPENDENCY_DIRECTORIES = setOf("node_modules")

        private const val NO_MATCH = "No matching files found."

        /** Said after an empty content search, so that an absence is not concluded from files that were not read. */
        private const val NOT_SEARCHED =
            " Hidden files and directories, node_modules and git-ignored files were not searched: pass a path " +
                "inside them to search them, or a fileName starting with \".\" for hidden files."

        /** "call again with offset=N for the next ones, or ", when N is an offset the tool accepts. */
        private fun nextPage(end: Int): String =
            if (end <= MAX_OFFSET) "call again with offset=$end for the next ones, or " else ""

        /** Orders paths directory by directory, then by name. */
        private val BY_PATH: Comparator<String> =
            Comparator { a, b ->
                val left = a.split('/')
                val right = b.split('/')
                left.zip(right).firstOrNull { (x, y) -> x != y }?.let { (x, y) -> x.compareTo(y) }
                    ?: left.size.compareTo(right.size)
            }

        /** True for a path segment that ripgrep skips by default: a hidden file or directory, or dependencies. */
        private fun isSkippedSegment(segment: String): Boolean =
            segment.startsWith(".") || segment in DEPENDENCY_DIRECTORIES
    }

    override val name: String = if (configName != null) "${configName}__searchFiles" else "FILES__searchFiles"

    override val description: String =
        """
        Search files by name and/or content. At least one of fileName or fileContent must be provided; with both,
        only the files whose name matches fileName are searched for fileContent. fileName is part of the name, or a
        glob on the whole name ("*.spec.ts", "*.{ts,tsx}").
        With fileContent: returns each matching line as "path:line:text" (literal text, case-insensitive), sorted by
        path, at most $MAX_MATCHES lines. A long line is cut around the match, with its length and the match position
        for readFile's startChar. Hidden files are searched only for a fileName starting with "."; node_modules
        and git-ignored files only for a path inside them. Read around a match with readFile.
        With fileName only: returns the matching paths, at most $MAX_PATHS.
        When results are cut, a [truncated] notice gives the totals and the files not shown: pass "offset" to see the
        next results, or narrow the search with path, fileTypes, fileName or a more specific fileContent.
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
                    "description": "Part of the name, or a glob on the whole name (\"user.service\", \"*.spec.ts\")"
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
                    "description": "Optional file extensions to restrict the search to (e.g. [\"ts\", \"d.ts\"])"
                },
                "offset": {
                    "type": "integer",
                    "minimum": 0,
                    "maximum": $MAX_OFFSET,
                    "description": "Results to skip, as a [truncated] notice gives to see the next ones. Default 0."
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
        val offset: Int? = null,
    )

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val params = input ?: Input()

        return try {
            if (params.fileName.isNullOrBlank() && params.fileContent.isNullOrEmpty()) {
                return ToolExecutionResult.error(
                    "At least one of fileName or fileContent must be provided",
                    errorType = "INVALID_INPUT",
                )
            }
            require(params.offset == null || params.offset >= 0) {
                "\"offset\" must be at least 0 (got ${params.offset})."
            }
            require(params.offset == null || params.offset <= MAX_OFFSET) {
                "\"offset\" must be at most $MAX_OFFSET (got ${params.offset}): narrow the search with path, " +
                    "fileTypes, fileName or a more specific fileContent."
            }

            val result = runIOWithTimeout(IO_TIMEOUT) { searchFiles(params) }
            ToolExecutionResult.success(result)
        } catch (e: TimeoutCancellationException) {
            ToolExecutionResult.error(
                "Search timed out after ${IO_TIMEOUT} seconds",
                errorType = "TIMEOUT",
                errorMessage = e.message,
            )
        } catch (e: RipgrepTimeout) {
            ToolExecutionResult.error(
                "Search timed out after $ripgrepTimeoutSeconds seconds: narrow it with path, fileTypes or fileName",
                errorType = "TIMEOUT",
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
        // Searching for whitespace is legitimate (a tab, a double space): only an empty text means no content search.
        val pattern = params.fileContent?.takeUnless { it.isEmpty() }
        val filters = Filters.of(params)
        val offset = params.offset ?: 0

        if (pattern == null) return pathList(candidates(searchRoot, filters, resolver, forContent = false), offset)

        // Each search fills its own sink: a ripgrep reader still running after a timeout cannot touch the fallback's.
        val matches =
            searchWithRipgrep(searchRoot, filters, pattern, resolver, offset)
                ?: MatchSink(pattern, offset).also { sink ->
                    candidates(searchRoot, filters, resolver, forContent = true).forEach { (file, relPath) ->
                        val content =
                            try {
                                // A file larger than readFile reads would not fit in memory whole: skipped.
                                if (Files.size(file) > readMaxSizeBytes) return@forEach
                                Files.readString(file).removePrefix(BOM)
                            } catch (e: Exception) {
                                logger.debug { "Skipping unreadable file $relPath: ${e.message}" }
                                return@forEach // Binary or unreadable
                            }
                        matchingLines(content, pattern).forEach { (line, text) -> sink.add(relPath, line, text) }
                    }
                }
        val rendered = matches.render()
        return if (rendered == NO_MATCH && !filters.includesHidden) rendered + NOT_SEARCHED else rendered
    }

    /**
     * The name and type filters, applied in Kotlin on both searches. Given to ripgrep as globs, they would whitelist
     * what they match, and bring back hidden files, node_modules and git-ignored files.
     *
     * - `fileName`: kept when the name contains it as a text, or, when it holds `*`, `?`, `[` or `{`, when the whole
     *   name matches it as a java.nio glob, both ignoring case. So "*.js" is a name ending in ".js" (not
     *   "package.json"), "*.{ts,tsx}" either extension, and a name with brackets such as "[id].tsx" is still found
     *   as a text. A `fileName` starting with "." asks for hidden files: [includesHidden].
     * - `fileTypes`: kept when the name ends with "." and one of them, ignoring case ("ts", "d.ts", ".ts"). An empty
     *   list is no filter.
     */
    private class Filters(
        private val name: String?,
        private val glob: PathMatcher?,
        private val suffixes: List<String>?,
    ) {
        val includesHidden: Boolean = name?.startsWith(".") == true

        fun accept(file: Path): Boolean {
            val fileName = file.name
            if (name != null && !fileName.contains(name, ignoreCase = true) &&
                glob?.matches(Path.of(fileName.lowercase())) != true
            ) {
                return false
            }
            return suffixes == null || suffixes.any { fileName.endsWith(it, ignoreCase = true) }
        }

        companion object {
            fun of(params: Input): Filters {
                val name = params.fileName?.takeUnless { it.isBlank() }
                // An invalid glob ("[a") is only a text.
                val glob =
                    name?.takeIf { it.any { c -> c in "*?[{" } }?.let {
                        runCatching { FileSystems.getDefault().getPathMatcher("glob:" + it.lowercase()) }.getOrNull()
                    }
                val suffixes =
                    params.fileTypes
                        ?.map { "." + it.trim().removePrefix(".") }
                        ?.filter { it.length > 1 }
                        ?.takeUnless { it.isEmpty() }
                return Filters(name, glob, suffixes)
            }
        }
    }

    /**
     * ripgrep's matching lines, or null when ripgrep cannot run or fails, so that the caller falls back to NIO.
     *
     * ripgrep gets no name or type glob (see [Filters]), so that its own rules keep hidden, git-ignored and
     * node_modules files out. Every reported file goes through the filters instead.
     */
    private fun searchWithRipgrep(
        searchRoot: Path,
        filters: Filters,
        pattern: String,
        resolver: BoundaryPathResolver,
        offset: Int,
    ): MatchSink? {
        val executable = ripgrep ?: return null
        // A line break cannot match a single line, ripgrep refuses it: the NIO search handles it.
        if (pattern.contains('\u0000') || pattern.startsWith("-") || pattern.length > 1000 ||
            pattern.contains('\n') || pattern.contains('\r')
        ) {
            logger.debug { "Ripgrep skipped: pattern sanitization failed" }
            return null
        }

        val command =
            buildList {
                add(executable)
                // A user's RIPGREP_CONFIG_PATH would change the output this parser reads (--column) and the files
                // searched (--hidden, --no-ignore).
                add("--no-config")
                // The path is followed by a NUL instead of ':', so that a ':' in a file name cannot shift the line.
                add("--null")
                add("--no-heading")
                add("--with-filename")
                add("--line-number")
                // Bounds the memory a giant minified line takes. The excerpt shown is cut around the match.
                add("--max-columns=$RIPGREP_COLUMNS")
                add("--max-columns-preview")
                add("--fixed-strings")
                add("--ignore-case")
                add("--color=never")
                // ripgrep skips hidden files itself, and node_modules only where a .gitignore says so. A fileName
                // starting with "." asks for hidden files, but never for the repository's own .git.
                if (filters.includesHidden) {
                    add("--hidden")
                    add("--glob=!.git")
                }
                DEPENDENCY_DIRECTORIES.forEach { add("--glob=!$it") }
                add("--")
                add(pattern)
                add(searchRoot.pathString)
            }

        var process: Process? = null
        return try {
            // Nothing reads ripgrep's errors: a full stderr pipe would block it until the timeout.
            val started = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process = started
            val sink = MatchSink(pattern, offset)

            // Anti-deadlock pattern: read stdout asynchronously
            val stdout =
                CompletableFuture.supplyAsync {
                    // Checking only the leaf would expose nested .git/config and symlinks to denied files or outside
                    // the scope: every file ripgrep reports is resolved, once.
                    var lastFile: String? = null
                    var lastRelPath: String? = null
                    var lastLines: List<String>? = null
                    var lastLinesRead = false
                    forEachLine(started.inputStream) { output ->
                        val separator = output.indexOf('\u0000')
                        if (separator < 0) return@forEachLine
                        val file = output.substring(0, separator)
                        val rest = output.substring(separator + 1)
                        val colon = rest.indexOf(':')
                        val line = rest.substring(0, colon.coerceAtLeast(0)).toIntOrNull() ?: return@forEachLine
                        if (file != lastFile) {
                            lastFile = file
                            lastLines = null
                            lastLinesRead = false
                            val path = Path.of(file)
                            lastRelPath =
                                path.takeIf { filters.accept(it) }
                                    ?.let { resolveAllowed(it, resolver) }
                                    ?.let { relativePath(path) }
                        }
                        val relPath = lastRelPath ?: return@forEachLine
                        val text = rest.substring(colon + 1)
                        if (!text.endsWith(RIPGREP_OMITTED)) {
                            sink.add(relPath, line, text)
                            return@forEachLine
                        }
                        // ripgrep cut the line: the match and the line's length are in the file, read once per file,
                        // failure included, and only for a line that can still be shown.
                        if (!sink.wants(relPath)) {
                            sink.add(relPath, line, text.removeSuffix(RIPGREP_OMITTED), cutAt = RIPGREP_COLUMNS)
                            return@forEachLine
                        }
                        if (!lastLinesRead) {
                            lastLines = linesOf(Path.of(file))
                            lastLinesRead = true
                        }
                        val whole = lastLines?.getOrNull(line - 1)
                        if (whole != null) {
                            sink.add(relPath, line, whole)
                        } else {
                            sink.add(relPath, line, text.removeSuffix(RIPGREP_OMITTED), cutAt = RIPGREP_COLUMNS)
                        }
                    }
                }

            val completed = started.waitFor(ripgrepTimeoutSeconds, TimeUnit.SECONDS)
            if (!completed) {
                started.destroyForcibly()
                throw RipgrepTimeout()
            }
            try {
                stdout.get(ripgrepTimeoutSeconds, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                throw RipgrepTimeout()
            }

            // 2 is also what ripgrep returns after an unreadable file or directory: what it found elsewhere stands.
            val exit = started.exitValue()
            when {
                exit == 0 || exit == 1 -> sink
                exit == 2 && sink.hasMatches -> {
                    logger.info { "Ripgrep reported errors, keeping its matches" }
                    sink
                }
                else -> {
                    logger.warn { "Ripgrep exit code $exit, falling back to NIO" }
                    null
                }
            }
        } catch (e: RipgrepTimeout) {
            logger.info { "Ripgrep timed out after ${ripgrepTimeoutSeconds}s" }
            throw e
        } catch (e: Exception) {
            // A failure to start rg quotes the working directory (OS user name): infoSafe keeps the exception message and
            // the throwable at DEBUG, and gives the class above it.
            logger.infoSafe(e) { "Ripgrep not available, falling back to NIO" }
            null
        } finally {
            process?.destroyForcibly()
        }
    }

    /**
     * Calls [consumer] with each `\n`-terminated line of [input], decoded as UTF-8. A lone `\r` stays in its line:
     * a line reader would end the line there and drop the rest of it.
     */
    private fun forEachLine(
        input: InputStream,
        consumer: (String) -> Unit,
    ) {
        input.bufferedReader(Charsets.UTF_8).use { reader ->
            val line = StringBuilder()
            val buffer = CharArray(8192)
            while (true) {
                val read = reader.read(buffer)
                if (read < 0) break
                for (i in 0 until read) {
                    if (buffer[i] == '\n') {
                        consumer(line.toString())
                        line.setLength(0)
                    } else {
                        line.append(buffer[i])
                    }
                }
            }
            if (line.isNotEmpty()) consumer(line.toString())
        }
    }

    /**
     * The lines of [file] split on `\n` only, or null when it is larger than [readMaxSizeBytes] or cannot be read as
     * UTF-8 text (ripgrep searches other encodings too).
     */
    private fun linesOf(file: Path): List<String>? =
        try {
            if (Files.size(file) > readMaxSizeBytes) null else Files.readString(file).removePrefix(BOM).split('\n')
        } catch (e: Exception) {
            logger.debug { "Cannot read ${file.name} again for its long line: ${e.message}" }
            null
        }


    /**
     * The allowed files under [searchRoot] that match the name and type filters, sorted by relative path.
     *
     * For a content search ([forContent]), hidden files and directories and `node_modules` below the search root are
     * left out, as ripgrep does. For a name search they are kept, and ranked after the other paths.
     */
    private fun candidates(
        searchRoot: Path,
        filters: Filters,
        resolver: BoundaryPathResolver,
        forContent: Boolean,
    ): List<Pair<Path, String>> {
        val results = mutableListOf<Pair<Path, String>>()

        Files.walkFileTree(
            searchRoot,
            emptySet<FileVisitOption>(),
            20,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult =
                    if (forContent && dir != searchRoot && skipped(dir.name, filters)) {
                        FileVisitResult.SKIP_SUBTREE
                    } else {
                        FileVisitResult.CONTINUE
                    }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (!Files.isRegularFile(file)) return FileVisitResult.CONTINUE
                    // The search root itself is searched even when hidden, as ripgrep searches a file it is given.
                    if (forContent && file != searchRoot && skipped(file.name, filters)) return FileVisitResult.CONTINUE
                    if (!filters.accept(file)) return FileVisitResult.CONTINUE
                    // Validate parents and symlink targets before reading a candidate.
                    val allowed = resolveAllowed(file, resolver) ?: return FileVisitResult.CONTINUE
                    results.add(allowed to relativePath(file))
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult = FileVisitResult.CONTINUE
            },
        )

        val skippedLast = compareBy<String> { relPath -> relPath.split('/').dropLast(1).any(::isSkippedSegment) }
        return results.sortedWith(compareBy(skippedLast.then(BY_PATH)) { it.second })
    }

    /**
     * A segment a content search leaves out: node_modules and the repository's .git always, a hidden one unless the
     * filters ask for it.
     */
    private fun skipped(
        segment: String,
        filters: Filters,
    ): Boolean =
        segment in DEPENDENCY_DIRECTORIES || segment == ".git" || (!filters.includesHidden && segment.startsWith("."))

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

    private fun pathList(
        files: List<Pair<Path, String>>,
        offset: Int,
    ): String {
        if (files.isEmpty()) return NO_MATCH
        if (offset >= files.size) return "No matching files past offset $offset (${files.size} matching files)."
        val window = files.drop(offset).take(MAX_PATHS)
        val end = offset + window.size
        val shown = window.joinToString("\n") { it.second }
        return when {
            end < files.size ->
                "$shown\n[truncated] ${files.size} matching files; ${offset + 1}-$end are shown, " +
                    nextPage(end) + "narrow the search with path, fileTypes or a more specific fileName."
            offset > 0 -> "$shown\n[paths ${offset + 1}-$end of ${files.size}]"
            else -> shown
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

    /**
     * Collects the matching lines of every file, whatever the order they come in, and renders the [MAX_MATCHES] that
     * follow [offset] in path then line order.
     *
     * Every file keeps its count, but only the files that can still reach that window keep their lines, already cut
     * for display: once the files sorting before one hold [offset] + [MAX_MATCHES] lines, it can never be shown, and
     * counts only grow. Memory stays around twice the window, whatever the number of matching files.
     */
    private class MatchSink(
        pattern: String,
        private val offset: Int,
    ) {
        private class FileMatches {
            val lines = mutableListOf<Pair<Int, String>>()
            var count = 0
            var dropped = false
        }

        /** The part of the pattern on its first line: what a matching line contains. */
        private val needle = pattern.substringBefore('\n').removeSuffix("\r")
        private val files = java.util.TreeMap<String, FileMatches>(BY_PATH)

        /** The files still holding lines, so that the last one is found without walking the others. */
        private val holding = java.util.TreeSet<String>(BY_PATH)

        /** No file needs more lines than the window can reach: the lines before [offset] and the window itself. */
        private val kept = offset + MAX_MATCHES
        private var held = 0

        val hasMatches: Boolean get() = files.isNotEmpty()

        /** False once [path] can no longer reach the window: its next lines would only be counted. */
        fun wants(path: String): Boolean = files[path]?.let { !it.dropped && it.lines.size < kept } ?: true

        /** Adds a matching line. [cutAt] is set when [text] is only the first [cutAt] characters of the line. */
        fun add(
            path: String,
            line: Int,
            text: String,
            cutAt: Int? = null,
        ) {
            val file = files.getOrPut(path) { FileMatches() }
            file.count++
            if (file.dropped || file.lines.size >= kept) return
            file.lines += line to display(text, cutAt)
            holding += path
            held++
            while (held > kept) {
                val last = holding.last()
                val lines = files.getValue(last).lines
                if (held - lines.size < kept) break
                held -= lines.size
                lines.clear()
                files.getValue(last).dropped = true
                holding -= last
            }
        }

        fun render(): String {
            if (files.isEmpty()) return NO_MATCH
            val total = files.values.sumOf { it.count }
            if (offset >= total) {
                return "No matching lines past offset $offset ($total matching lines in ${files.size} files)."
            }

            val shown = mutableListOf<String>()
            val after = mutableListOf<String>()
            var position = 0
            for ((path, file) in files) {
                val sorted = file.lines.sortedBy { it.first }
                var later = 0
                // Positions past what the file kept are never shown: the window is full by then.
                for (index in 0 until file.count) {
                    when {
                        position < offset -> Unit
                        shown.size < MAX_MATCHES -> {
                            val (line, text) = sorted[index]
                            shown += "$path:$line:$text"
                        }
                        else -> later++
                    }
                    position++
                }
                if (later > 0) after += "$path: $later ${if (later < file.count) "more " else ""}${linesWord(later)}"
            }
            val end = offset + shown.size
            if (after.isEmpty()) {
                val where = if (offset > 0) "\n[lines ${offset + 1}-$end of $total matching lines]" else ""
                return shown.joinToString("\n") + where
            }

            val listed = after.take(MAX_PATHS)
            val more = if (after.size > MAX_PATHS) "\n... and ${after.size - MAX_PATHS} more files" else ""
            return shown.joinToString("\n") +
                "\n[truncated] $total matching lines in ${files.size} files; ${offset + 1}-$end are shown. " +
                "Files with lines after these:\n" + listed.joinToString("\n") + more + "\n" +
                (nextPage(end) + "narrow the search with path, fileTypes, fileName or a more specific fileContent.")
                    .replaceFirstChar { it.uppercase() }
        }

        private fun linesWord(count: Int): String = if (count == 1) "line" else "lines"

        /**
         * The line without a final `\r`. Past [MAX_MATCH_LINE_CHARS], cut around the match and followed by its length
         * and the match's 1-based position, which `readFile` takes as `startChar`. When only the first [cutAt] bytes
         * of the line are known (ripgrep counts columns in bytes), the length is given as more than [cutAt] bytes.
         */
        private fun display(
            text: String,
            cutAt: Int?,
        ): String {
            val line = text.removeSuffix("\r")
            if (cutAt == null && line.length <= MAX_MATCH_LINE_CHARS) return line
            val at = line.indexOf(needle, ignoreCase = true)
            val length =
                if (cutAt == null) "line of ${line.length} characters" else "line longer than $cutAt bytes"
            val where = if (at < 0) " [$length]" else " [$length, match at character ${at + 1}]"
            if (at < 0 || at + needle.length <= MAX_MATCH_LINE_CHARS) {
                return line.clampedToLength(MAX_MATCH_LINE_CHARS) + "…" + where
            }
            // Never start on the second half of a surrogate pair.
            var start = (at - MATCH_LEAD_CHARS).coerceAtLeast(0)
            if (start > 0 && line[start].isLowSurrogate()) start++
            val excerpt = line.substring(start).clampedToLength(MAX_MATCH_LINE_CHARS)
            val lead = if (start > 0) "…" else ""
            val tail = if (cutAt != null || start + excerpt.length < line.length) "…" else ""
            return lead + excerpt + tail + where
        }
    }
}
