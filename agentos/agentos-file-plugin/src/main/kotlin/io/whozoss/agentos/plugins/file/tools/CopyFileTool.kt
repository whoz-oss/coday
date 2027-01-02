package io.whozoss.agentos.plugins.file.tools

import io.whozoss.agentos.plugins.file.BoundaryPathResolver
import io.whozoss.agentos.plugins.file.SensitiveFilePatterns
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.TimeoutCancellationException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Copy a file to a new path within the configured root directory, byte for byte.
 *
 * Create-only: it never overwrites, and it only copies regular files (no directories). Every refusal is an
 * error result with an explicit error type.
 */
class CopyFileTool(
    private val projectRoot: Path,
    private val configName: String? = null,
    private val denyPatterns: List<String> = SensitiveFilePatterns.DEFAULT_PATTERNS,
    private val scopeGuidance: String? = null,
) : StandardTool<CopyFileTool.Input> {
    companion object {
        private const val IO_TIMEOUT = 30L
    }

    /** A refusal that must reach the agent as a failed tool result, with its own error type. */
    private class CopyRefusedException(
        val errorType: String,
        message: String,
    ) : RuntimeException(message)

    override val name: String = if (configName != null) "${configName}__copyFile" else "FILES__copyFile"

    override val description: String =
        """
        Copy a file to a new path in the same place, byte for byte (works for images, PDFs and any binary). Fails if the source is missing or a directory, the destination already exists, or either path is protected.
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
                "from": {
                    "type": "string",
                    "description": "Source relative file path (e.g. \"img/logo.png\")"
                },
                "to": {
                    "type": "string",
                    "description": "Destination relative file path (e.g. \"report/logo.png\")"
                }
            },
            "required": ["from", "to"],
            "additionalProperties": false
        }
        """.trimIndent()

    data class Input(
        val from: String = "",
        val to: String = "",
    )

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult {
        val params = input ?: Input()

        return try {
            val result = runIOWithTimeout(IO_TIMEOUT) { copyFile(params.from, params.to) }
            ToolExecutionResult.success(result)
        } catch (e: TimeoutCancellationException) {
            ToolExecutionResult.error(
                "Operation timed out after $IO_TIMEOUT seconds",
                errorType = "TIMEOUT",
                errorMessage = e.message,
            )
        } catch (e: CopyRefusedException) {
            ToolExecutionResult.error(
                e.message ?: "Copy refused",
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
                "Error copying file: ${e.message}",
                errorType = "COPY_ERROR",
                errorMessage = e.message,
            )
        }
    }

    private fun copyFile(
        from: String,
        to: String,
    ): String {
        val resolver = BoundaryPathResolver(projectRoot, denyPatterns)
        val resolvedFrom = resolver.resolve(from, createIntent = false)
        val resolvedTo = resolver.resolve(to, createIntent = true)

        if (!Files.isRegularFile(resolvedFrom)) {
            throw CopyRefusedException("INVALID_INPUT", "Only files can be copied: $from")
        }
        if (Files.exists(resolvedTo, LinkOption.NOFOLLOW_LINKS)) {
            throw destinationExists(to)
        }

        resolvedTo.parent?.let { Files.createDirectories(it) }

        return try {
            // No REPLACE_EXISTING: the copy is create-only.
            Files.copy(resolvedFrom, resolvedTo)
            "File copied successfully (${Files.size(resolvedTo)} bytes)"
        } catch (e: FileAlreadyExistsException) {
            throw destinationExists(to)
        } catch (e: NoSuchFileException) {
            throw CopyRefusedException("NOT_FOUND", "Source file not found: $from")
        }
    }

    private fun destinationExists(to: String) =
        CopyRefusedException(
            "DESTINATION_EXISTS",
            "Destination already exists: $to. Choose another destination or remove it first.",
        )
}
