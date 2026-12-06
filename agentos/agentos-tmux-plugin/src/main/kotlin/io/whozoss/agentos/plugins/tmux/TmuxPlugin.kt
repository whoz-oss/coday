package io.whozoss.agentos.plugins.tmux

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import mu.KLogging
import org.pf4j.Extension
import org.pf4j.Plugin

class TmuxPlugin : Plugin() {
    override fun start() {
        logger.info { "Tmux Plugin started!" }
    }

    override fun stop() {
        logger.info { "Tmux Plugin stopped!" }
    }

    companion object : KLogging()
}

/**
 * Tool provider for the Tmux integration.
 *
 * Declares [configSchema] so the service exposes it via IntegrationTypeRegistry,
 * and instantiates [TmuxTool] with the optional [workingDirectory] drawn from
 * the persisted IntegrationConfig parameters (or null if no config is stored,
 * in which case the tool falls back to the user's home directory).
 */
@Extension
class TmuxToolProvider : ToolPlugin {
    override val integrationType: String = "TMUX"

    override val configSchema: JsonNode = CONFIG_SCHEMA

    override fun provideTools(
        config: JsonNode?,
        configName: String?,
        context: ToolContext?,
    ): List<StandardTool<*>> {
        val workingDirectory =
            config
                ?.get("workingDirectory")
                ?.asText()
                ?.takeIf { it.isNotBlank() }
        return listOf(
            TmuxTool(workingDirectory = workingDirectory, configName = configName),
            WaitTool(configName = configName),
        )
    }

    companion object : KLogging() {
        private val CONFIG_SCHEMA: JsonNode =
            jacksonObjectMapper().readTree(
                """
                {
                    "type": "object",
                    "title": "Tmux Configuration",
                    "description": "Configuration for the Tmux integration.",
                    "properties": {
                        "workingDirectory": {
                            "type": "string",
                            "title": "Working Directory",
                            "description": "Absolute path used as the working directory when creating new tmux sessions. Defaults to the user home directory if omitted. Write {{NAMESPACE_CONFIG_PATH}} to use the namespace config path, or the same location inside the case's Git worktree when the case has one: this is the token to use for sessions that must run in the code. Write {{CASE_EXCHANGE}} for the current case's own files directory, or {{NAMESPACE_EXCHANGE}} for the namespace shared one, which asks the user running the agent for Namespace WRITE. A token this run cannot resolve removes this integration from the run."
                        }
                    },
                    "additionalProperties": false
                }
                """.trimIndent(),
            )
    }
}
