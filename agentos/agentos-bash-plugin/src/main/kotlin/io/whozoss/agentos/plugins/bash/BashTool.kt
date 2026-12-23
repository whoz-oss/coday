package io.whozoss.agentos.plugins.bash

import tools.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import mu.KLogging
import java.io.File

/**
 * A [StandardTool] that executes a configured bash command.
 *
 * Two modes depending on whether the command contains [PARAMETERS_PLACEHOLDER]:
 *
 * - **Fixed command** (`PARAMETERS` absent): the tool takes no input. The LLM calls it
 *   with an empty object `{}`. The command runs as-is.
 *
 * - **Parameterised command** (`PARAMETERS` present): the tool exposes a single required
 *   `parameters` string field. At runtime the literal string `PARAMETERS` in the command
 *   is replaced by the value supplied by the LLM.
 *
 * The `inputSchema` is generated accordingly so the LLM sees the right contract.
 *
 * **Auth Setting.** When one is bound to the integration, the secret of the user running the case is
 * available to the command as environment variables named after that Auth Setting ([BashAuthVariables]:
 * `$GITHUB_TOKEN` for a setting named `GITHUB_TOKEN`, plus `$GITHUB_TOKEN_USERNAME` for basic auth). It is resolved
 * by the first command that runs, shared by the tools of the integration through [auth], and never put in
 * the command text. If the binding yields no usable credential, or the Auth Setting name cannot be a variable
 * name, the command is not run and the tool answers `AUTH_MISSING`. The secret value is replaced by `***` in
 * the stdout and stderr returned to the LLM; this is defence in depth, not a guarantee: a command can encode a
 * value, and the output is truncated before the replacement. With no Auth Setting bound, nothing changes.
 *
 * @param auth The run's authentication; defaults to [BashRunAuth.NONE] (no variable injected).
 */
class BashTool(
    private val toolConfig: BashToolConfig,
    private val integrationConfig: BashIntegrationConfig,
    configName: String? = null,
    private val auth: BashRunAuth = BashRunAuth.NONE,
    private val executor: io.whozoss.agentos.sdk.tool.WorkspaceExecutor? = null,
) : StandardTool<BashTool.Input> {
    private val isParameterised: Boolean = toolConfig.command.contains(PARAMETERS_PLACEHOLDER)

    override val name: String = if (configName != null) "${configName}__${toolConfig.name}" else toolConfig.name

    override val description: String =
        buildString {
            append(toolConfig.description)
            if (isParameterised) {
                append("\n\nParameters: ")
                append(toolConfig.parametersDescription)
            }
        }

    override val version: String = "1.0.0"

    override val paramType: Class<Input> = Input::class.java

    override val inputSchema: String =
        when {
            isParameterised ->
                $$"""
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "type": "object",
                    "properties": {
                        "parameters": {
                            "type": "string",
                            "description": $${objectMapper.writeValueAsString(toolConfig.parametersDescription)}
                        }
                    },
                    "required": ["parameters"],
                    "additionalProperties": false
                }
                """.trimIndent()
            else ->
                $$"""
                {
                    "$schema": "https://json-schema.org/draft/2020-12/schema",
                    "type": "object",
                    "properties": {},
                    "additionalProperties": false
                }
                """.trimIndent()
        }

    data class Input(
        val parameters: String? = null,
    )

    companion object : KLogging() {
        private val objectMapper = jacksonObjectMapper()
    }

    override suspend fun execute(input: Input?, context: ToolContext): ToolExecutionResult {
        val resolvedCommand =
            resolveCommand(input)
                ?: return ToolExecutionResult.error(
                    "Error: tool '${toolConfig.name}' requires a 'parameters' value but none was provided",
                    errorType = "INVALID_INPUT",
                )

        // Resolved after the input check: an invalid call must not prompt the user to authorize.
        val variables =
            when (val authEnvironment = auth.environment()) {
                is BashAuthEnvironment.None -> null
                is BashAuthEnvironment.Variables -> authEnvironment
                is BashAuthEnvironment.Missing -> return ToolExecutionResult.error(
                    output = "Error: ${authEnvironment.reason}",
                    errorType = "AUTH_MISSING",
                    errorMessage = authEnvironment.reason,
                )
            }

        val timeout = toolConfig.timeoutSeconds ?: integrationConfig.defaultTimeoutSeconds
        val result = if (executor == null) {
            BashCommandExecutor.execute(resolvedCommand, resolveWorkingDirectory(), timeout, environment = variables?.values ?: emptyMap())
        } else {
            val directory = "/workspace" + (toolConfig.path?.let { "/$it" } ?: "")
            try {
                val response = executor.execute(resolvedCommand, directory, timeout)
                if (response.timedOut) BashExecutionResult.Timeout(timeout)
                else BashExecutionResult.Completed(response.exitCode, response.stdout, response.stderr)
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (_: Exception) {
                BashExecutionResult.Error("Sandbox execution failed or was denied. No local fallback.")
            }
        }
        return when (result) {
            is BashExecutionResult.Completed ->
                when {
                    result.exitCode != 0 -> ToolExecutionResult.error(
                        output = formatCompleted(result, variables),
                        errorType = "NONZERO_EXIT",
                        errorMessage = "Command exited with code ${result.exitCode}",
                    )
                    else -> ToolExecutionResult.success(formatCompleted(result, variables))
                }
            is BashExecutionResult.Timeout -> ToolExecutionResult.error(
                output = "Error: command timed out after ${result.timeoutSeconds} seconds",
                errorType = "TIMEOUT",
                errorMessage = "Command timed out after ${result.timeoutSeconds} seconds",
            )
            is BashExecutionResult.Error -> ToolExecutionResult.error(
                output = "Error: ${result.message}",
                errorType = "EXECUTION_ERROR",
                errorMessage = result.message,
            )
        }
    }

    /**
     * Returns the final command string with [PARAMETERS_PLACEHOLDER] substituted,
     * or null if the tool is parameterised but no valid parameters value was supplied.
     */
    private fun resolveCommand(input: Input?): String? =
        when {
            !isParameterised -> toolConfig.command
            else ->
                input
                    ?.parameters
                    ?.takeIf { it.isNotBlank() }
                    ?.let { toolConfig.command.replace(PARAMETERS_PLACEHOLDER, it) }
        }

    private fun resolveWorkingDirectory(): File {
        val base = File(integrationConfig.workingDirectory)
        return when {
            toolConfig.path.isNullOrBlank() -> base
            else -> File(base, toolConfig.path)
        }
    }

    private fun formatCompleted(result: BashExecutionResult.Completed, variables: BashAuthEnvironment.Variables?): String {
        fun redacted(text: String): String = variables?.redact(text) ?: text
        val stdout = redacted(result.stdout)
        val stderr = redacted(result.stderr)
        return buildString {
            if (stdout.isNotBlank()) {
                append(stdout)
            }
            if (stderr.isNotBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("Stderr:\n")
                append(stderr)
            }
            if (result.exitCode != 0) {
                if (isNotEmpty()) append("\n\n")
                append("Exit code: ${result.exitCode}")
            }
            if (isEmpty()) {
                append("(no output)")
            }
            result.workingDirectory?.let {
                append(if (endsWith("\n")) "\n" else "\n\n")
                append("Working directory: ")
                append(it)
            }
        }
    }
}
