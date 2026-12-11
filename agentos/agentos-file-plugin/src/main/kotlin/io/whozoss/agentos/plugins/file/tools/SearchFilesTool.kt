package io.whozoss.agentos.plugins.file.tools

import io.whozoss.agentos.plugins.file.BoundaryPathResolver
import io.whozoss.agentos.plugins.file.SensitiveFilePatterns
import io.whozoss.agentos.plugins.file.UnicodeNames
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
 * Search for files by name and/or content.
 *
 * Uses ripgrep when available, falls back to Java NIO.
 * Implements smart return: returns content if total size ≤ 200KB, otherwise just paths.
 */
class SearchFilesTool(
    private val projectRoot: Path,
    private val configName: String? = null,
    private val denyPatterns: List<String> = SensitiveFilePatterns.DEFAULT_PATTERNS,
) : StandardTool<SearchFilesTool.Input> {
    companion object : KLogging() {
        private const val IO_TIMEOUT = 30L
        private const val CONTENT_THRESHOLD = 200 * 1024 // 200 KB
    }

    override val name: String = if (configName != null) "${configName}__searchFiles" else "FILES__searchFiles"

    override val description: String =
        """
        Search for files by name pattern and/or content text. At least one of fileName or fileContent must be provided.
        When both are provided, only files whose name matches fileName AND whose content matches fileContent are returned.
        If the total size of matching files is reasonable, their content is returned directly.
        Otherwise, only the list of matching relative paths is returned.
        """.trimIndent()

    override val version: String = "1.0.0"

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

        // Try ripgrep first if fileContent is provided
        val results =
            if (!params.fileContent.isNullOrBlank()) {
                searchWithRipgrep(searchRoot, params) ?: searchWithNIO(searchRoot, params, resolver)
            } else {
                searchWithNIO(searchRoot, params, resolver)
            }

        return buildSearchResult(results, resolver)
    }

    private fun searchWithRipgrep(
        searchRoot: Path,
        params: Input,
    ): List<Path>? {
        var process: Process? = null
        return try {
            // Sanitize pattern
            val pattern = params.fileContent ?: return null
            if (pattern.contains('\u0000') || pattern.startsWith("-") || pattern.length > 1000) {
                logger.debug { "Ripgrep skipped: pattern sanitization failed" }
                return null // Fallback to NIO
            }

            val command =
                buildList {
                    add("rg")
                    add("--files-with-matches")
                    add("--fixed-strings")
                    add("--ignore-case")
                    add("--color=never")
                    // The glob compares bytes: only use it for queries that normalization cannot affect.
                    // Other queries are matched by the shared name predicate on the results below.
                    params.fileName?.takeUnless { UnicodeNames.isNormalizationSensitive(it) }?.let {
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

            process = ProcessBuilder(command).start()

            // Anti-deadlock pattern: read stdout asynchronously
            val stdoutFuture =
                CompletableFuture.supplyAsync {
                    process!!.inputStream.bufferedReader().use { it.readLines() }
                }

            val completed = process.waitFor(IO_TIMEOUT, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                throw TimeoutException("Ripgrep timeout after ${IO_TIMEOUT}s")
            }

            val lines = stdoutFuture.get()

            if (process.exitValue() == 0 || process.exitValue() == 1) {
                lines
                    .map { Path.of(it) }
                    .filter { params.fileName == null || nameMatches(it.name, params.fileName) }
            } else {
                logger.warn { "Ripgrep exit code ${process.exitValue()}, falling back to NIO" }
                null // Error, fallback to NIO
            }
        } catch (e: Exception) {
            logger.info { "Ripgrep not available (${e.message}), falling back to NIO" }
            null // Ripgrep not available or failed, fallback to NIO
        } finally {
            process?.destroyForcibly()
        }
    }

    private fun searchWithNIO(
        searchRoot: Path,
        params: Input,
        resolver: BoundaryPathResolver,
    ): List<Path> {
        val results = mutableListOf<Path>()

        Files.walk(searchRoot, 20).use { stream ->
            stream.forEach { path ->
                if (!Files.isRegularFile(path)) return@forEach

                // Filter by fileName
                if (params.fileName != null && !nameMatches(path.name, params.fileName)) {
                    return@forEach
                }

                // Filter by fileType
                if (params.fileTypes != null) {
                    val ext = path.name.substringAfterLast('.', "")
                    if (!params.fileTypes.contains(ext)) return@forEach
                }

                // Validate parents and symlink targets before reading a candidate.
                val allowed = resolveAllowed(path, resolver) ?: return@forEach

                // Filter by fileContent
                if (params.fileContent != null) {
                    try {
                        val content = Files.readString(allowed)
                        if (!content.contains(params.fileContent, ignoreCase = true)) {
                            return@forEach
                        }
                    } catch (e: Exception) {
                        logger.debug { "Skipping unreadable file ${projectRoot.relativize(path)}: ${e.message}" }
                        return@forEach // Skip unreadable files
                    }
                }

                results.add(path)
            }
        }

        return results
    }

    private fun nameMatches(
        fileName: String,
        query: String,
    ): Boolean = UnicodeNames.comparisonKey(fileName).contains(UnicodeNames.comparisonKey(query), ignoreCase = true)

    private fun resolveAllowed(file: Path, resolver: BoundaryPathResolver): Path? =
        try {
            resolver.resolve(projectRoot.toRealPath().relativize(file).pathString, createIntent = false)
        } catch (_: IllegalArgumentException) {
            null
        }

    private fun buildSearchResult(files: List<Path>, resolver: BoundaryPathResolver): String {
        if (files.isEmpty()) {
            return "No matching files found."
        }

        // Resolve every result, including ripgrep matches: checking only the leaf would
        // expose nested .git/config and symlinks to denied files or outside the scope.
        val allowedFiles =
            files.mapNotNull { file ->
                val allowed = resolveAllowed(file, resolver) ?: return@mapNotNull null
                allowed to projectRoot.toRealPath().relativize(file).pathString
            }

        if (allowedFiles.isEmpty()) {
            return "No matching files found."
        }

        // Calculate total size
        var totalSize = 0L
        val contents = mutableListOf<Pair<String, String?>>()

        for ((file, relPath) in allowedFiles) {
            try {
                val content = Files.readString(file)
                totalSize += content.length
                contents.add(relPath to content)

                if (totalSize > CONTENT_THRESHOLD) break
            } catch (e: Exception) {
                contents.add(relPath to null) // Binary or unreadable
            }
        }

        // If total size exceeds threshold, return paths only
        if (totalSize > CONTENT_THRESHOLD || contents.size < allowedFiles.size) {
            return allowedFiles.map { (_, relPath) -> relPath }.joinToString("\n")
        }

        // Return content with headers
        return contents.joinToString("\n\n") { (relPath, content) ->
            val header = "=== $relPath ==="
            val body = content ?: "[binary or unreadable]"
            "$header\n$body"
        }
    }

}
