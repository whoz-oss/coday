package io.whozoss.agentos.exchange

import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.sdk.util.SensitiveFileDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import java.io.IOException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/**
 * Copies or moves one file between the exchange scopes of a run (case files, namespace shared files and, in a
 * project case, project files), byte for byte.
 *
 * It lives in the service, and not in the file plugin, because a plugin instance is bound to one root:
 * only the service knows both roots of a run and the invoking user's rights on each. It mirrors
 * [io.whozoss.agentos.delegation.DelegationTool]: never registered globally, instantiated per run by
 * [io.whozoss.agentos.agent.AgentServiceImpl.grantExchangeTools], and only when two scopes are granted
 * and at least one is writable. Any pair of distinct granted scopes is allowed, with the rules below.
 *
 * The rules are those of the per-scope tools: the destination scope must be in [writable] (the user may
 * write there and the agent's allowlist left a way to write), and the source scope of a move must be in
 * [removable] (the user may write there and the allowlist allows `moveFile` or `remove`), because a move
 * takes the source away. The paths go through [denyPatterns] segment by segment, then through
 * [ExchangeStorageService.copyFile], which is create-only, streamed, and refuses links, traversal and
 * reserved entries.
 *
 * Every refusal is an error result with an explicit error type and a sentence naming the reason. No message
 * carries an absolute server path: the underlying exceptions are replaced by generic sentences.
 *
 * The description and the input schema are constants on purpose: tool definitions sit in the provider's cached prompt
 * prefix. They are the historical ones when no project scope is granted ([projectRoot] null), and a second constant
 * pair, naming the three scopes, otherwise.
 */
class ExchangeTransferTool(
    /** Root of the case scope, null when the run was not granted it (then the scope "case" is refused). */
    private val caseRoot: Path?,
    /** Root of the namespace scope, null when the run was not granted it (then the scope "namespace" is refused). */
    private val namespaceRoot: Path?,
    private val writable: Set<Scope>,
    private val removable: Set<Scope>,
    private val exchangeStorageService: ExchangeStorageService,
    private val denyPatterns: List<String>,
    /** Root of the project scope, null when the run was not granted it (then the scope "project" is refused). */
    private val projectRoot: Path? = null,
) : StandardTool<ExchangeTransferTool.Input> {
    /** The exchange scopes, spelled as the model writes them. */
    enum class Scope(
        val value: String,
        val toolPrefix: String,
    ) {
        CASE("case", ExchangeIntegrationTypes.CASE_CONFIG_NAME),
        NAMESPACE("namespace", ExchangeIntegrationTypes.NAMESPACE_CONFIG_NAME),
        PROJECT("project", ExchangeIntegrationTypes.PROJECT_CONFIG_NAME),
        ;

        companion object {
            fun parse(value: String): Scope? = entries.firstOrNull { it.value.equals(value.trim(), ignoreCase = true) }
        }
    }

    data class Input(
        val fromScope: String = "",
        val from: String = "",
        val toScope: String = "",
        val to: String = "",
        val mode: String = "copy",
    )

    /** A refusal that must reach the agent as a failed tool result, with its own error type. */
    private class TransferRefusedException(
        val errorType: String,
        message: String,
    ) : RuntimeException(message)

    override val name: String = TOOL_NAME

    override val description: String =
        when (projectRoot) {
            null -> DESCRIPTION_TWO_SCOPES
            else -> DESCRIPTION_THREE_SCOPES
        }

    override val version: String = "1.0.0"

    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.WRITE

    override val paramType: Class<Input> = Input::class.java

    override val inputSchema: String =
        when (projectRoot) {
            null -> inputSchemaFor(listOf("case", "namespace"))
            else -> inputSchemaFor(listOf("case", "project", "namespace"))
        }

    override suspend fun execute(
        input: Input?,
        context: ToolContext,
    ): ToolExecutionResult =
        try {
            withTimeout(IO_TIMEOUT_SECONDS.seconds) {
                withContext(Dispatchers.IO) { transfer(input ?: Input()) }
            }
        } catch (e: TimeoutCancellationException) {
            logger.warnSafe(e) { "Transfer timed out" }
            ToolExecutionResult.error(
                "Operation timed out after $IO_TIMEOUT_SECONDS seconds",
                errorType = "TIMEOUT",
            )
        } catch (e: TransferRefusedException) {
            ToolExecutionResult.error(e.message ?: "Transfer refused", errorType = e.errorType, errorMessage = e.message)
        } catch (e: FileExistsException) {
            ToolExecutionResult.error(
                "Destination already exists. Choose another destination.",
                errorType = "DESTINATION_EXISTS",
            )
        } catch (e: NoSuchFileException) {
            ToolExecutionResult.error(
                "Source file not found, or not a regular file.",
                errorType = "NOT_FOUND",
            )
        } catch (e: InvalidExchangePathException) {
            // Its messages carry the requested relative path only, never an absolute one.
            ToolExecutionResult.error(e.message ?: "Invalid path", errorType = "INVALID_PATH", errorMessage = e.message)
        } catch (e: IOException) {
            // The raw NIO message carries absolute server paths: DEBUG only, never returned.
            logger.warnSafe(e) { "Exchange transfer failed" }
            ToolExecutionResult.error("The file could not be transferred.", errorType = "TRANSFER_ERROR")
        }

    private fun transfer(params: Input): ToolExecutionResult {
        val fromScope = requireScope(params.fromScope, "fromScope")
        val toScope = requireScope(params.toScope, "toScope")
        val move = isMove(params.mode)
        requireDifferentScopes(fromScope, toScope)
        requireWritable(toScope, move, fromScope)
        requireNotProtected(params.from)
        requireNotProtected(params.to)

        val copied =
            exchangeStorageService.copyFile(requiredRootOf(fromScope), params.from, requiredRootOf(toScope), params.to)
        val verb = if (move) "Moved" else "Copied"
        val summary = "$verb ${fromScope.value}:${params.from} to ${toScope.value}:${params.to} (${copied.size} bytes)"
        return ToolExecutionResult.success(
            when (move) {
                true -> summary + removeSource(fromScope, params.from)
                false -> summary
            },
        )
    }

    /**
     * Removes the source of a move once the copy exists. A failure here is not an error of the tool: the
     * copy is in place, and the agent must be told the source is still there.
     */
    private fun removeSource(
        fromScope: Scope,
        from: String,
    ): String =
        try {
            exchangeStorageService.delete(requiredRootOf(fromScope), from)
            ""
        } catch (e: Exception) {
            logger.warnSafe(e) { "Transfer: the copy exists but the source could not be removed" }
            ". The copy exists, but the source could not be removed: it is still in place."
        }

    private fun requireScope(
        value: String,
        field: String,
    ): Scope =
        Scope.parse(value)?.takeIf { rootOf(it) != null }
            ?: throw TransferRefusedException(
                "INVALID_INPUT",
                "Invalid $field: expected one of ${granted().joinToString { "\"${it.value}\"" }}.",
            )

    /** The scopes this run holds, in the order the model is told about them. */
    private fun granted(): List<Scope> = listOf(Scope.CASE, Scope.PROJECT, Scope.NAMESPACE).filter { rootOf(it) != null }

    private fun isMove(mode: String): Boolean =
        when (mode.trim().lowercase()) {
            "", MODE_COPY -> false
            MODE_MOVE -> true
            else -> throw TransferRefusedException("INVALID_INPUT", "Invalid mode: expected \"copy\" or \"move\".")
        }

    private fun requireDifferentScopes(
        fromScope: Scope,
        toScope: Scope,
    ) {
        if (fromScope == toScope) {
            throw TransferRefusedException(
                "INVALID_INPUT",
                "Same scope: use ${fromScope.toolPrefix}__copyFile or ${fromScope.toolPrefix}__moveFile.",
            )
        }
    }

    private fun requireWritable(
        toScope: Scope,
        move: Boolean,
        fromScope: Scope,
    ) {
        if (toScope !in writable) {
            throw TransferRefusedException(
                "SCOPE_READ_ONLY",
                "The ${toScope.value} files are read-only for you on this run: nothing was changed.",
            )
        }
        if (move && fromScope !in removable) {
            throw TransferRefusedException(
                "SCOPE_READ_ONLY",
                "Files cannot be removed from the ${fromScope.value} files on this run: use mode copy. " +
                    "Nothing was changed.",
            )
        }
    }

    /** Every segment is tested, so a protected directory covers what is below it, as in the file plugin. */
    private fun requireNotProtected(path: String) {
        val protectedSegment =
            path
                .split('/', '\\')
                .filter { it.isNotEmpty() }
                .any { segment -> denyPatterns.any { SensitiveFileDetector.matchesGlob(segment, it) } }
        if (protectedSegment) {
            throw TransferRefusedException("ACCESS_DENIED", "Access denied: path matches a protected pattern.")
        }
    }

    private fun rootOf(scope: Scope): Path? =
        when (scope) {
            Scope.CASE -> caseRoot
            Scope.NAMESPACE -> namespaceRoot
            Scope.PROJECT -> projectRoot
        }

    private fun requiredRootOf(scope: Scope): Path = checkNotNull(rootOf(scope)) { "The ${scope.value} scope is not granted" }

    companion object : KLogging() {
        const val TOOL_NAME = "exchange__transferFile"
        private const val IO_TIMEOUT_SECONDS = 30L
        private const val MODE_COPY = "copy"
        private const val MODE_MOVE = "move"

        private const val DESCRIPTION_TWO_SCOPES =
            "Copy or move one file between the case files (case-exchange) and the namespace shared files " +
                "(namespace-exchange), byte for byte. Use the per-scope copyFile/moveFile inside one scope. " +
                "Fails, changing nothing, if the destination exists, a path is protected, or the destination scope " +
                "is read-only for you."

        private const val DESCRIPTION_THREE_SCOPES =
            "Copy or move one file between the case files (case-exchange), the project files (project-exchange) " +
                "and the namespace shared files (namespace-exchange), byte for byte. Use the per-scope " +
                "copyFile/moveFile inside one scope. Fails, changing nothing, if the destination exists, a path is " +
                "protected, or the destination scope is read-only for you."

        // language=JSON
        private fun inputSchemaFor(scopes: List<String>): String {
            val enumValues = scopes.joinToString(", ") { "\"$it\"" }
            return """
                {
                    "type": "object",
                    "properties": {
                        "fromScope": {
                            "type": "string",
                            "enum": [$enumValues],
                            "description": "Scope of the source file"
                        },
                        "from": {
                            "type": "string",
                            "description": "Source relative file path in that scope (e.g. \"img/logo.png\")"
                        },
                        "toScope": {
                            "type": "string",
                            "enum": [$enumValues],
                            "description": "Scope of the destination file, the other one"
                        },
                        "to": {
                            "type": "string",
                            "description": "Destination relative file path in that scope"
                        },
                        "mode": {
                            "type": "string",
                            "enum": ["copy", "move"],
                            "default": "copy",
                            "description": "copy keeps the source, move removes it once copied"
                        }
                    },
                    "required": ["fromScope", "from", "toScope", "to"],
                    "additionalProperties": false
                }
                """.trimIndent()
        }
    }
}
