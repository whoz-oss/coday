package io.whozoss.agentos.plugins.mcp

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import mu.KLogging
import org.pf4j.Extension

/**
 * Tool provider for the MCP_STDIO integration type.
 *
 * [provideTools] is called just before each agent run. It:
 * 1. Parses and validates the [IntegrationConfig] parameters.
 * 2. Acquires a (possibly cached) [StdioMcpConnection] from the pool.
 * 3. Returns one [McpTool] per tool advertised by the MCP server.
 *
 * The pool ensures the underlying child process is started at most once per
 * unique server configuration, regardless of how many agent runs are active.
 */
@Extension
class McpToolProvider : ToolPlugin {
    override val integrationType: String = "MCP_STDIO"

    override val configSchema: JsonNode = CONFIG_SCHEMA

    override fun provideTools(
        config: JsonNode?,
        configName: String?,
        context: ToolContext?,
    ): List<StandardTool<*>> {
        if (config == null || config.isNull) {
            logger.warn { "MCP_STDIO integration '$configName': no config provided, skipping" }
            return emptyList()
        }

        val serverConfig =
            try {
                McpConfigParser.parse(config)
            } catch (e: IllegalArgumentException) {
                // The parser messages quote config values: class name above DEBUG.
                logger.error { "MCP_STDIO integration '$configName': invalid config (${e::class.simpleName})" }
                logger.debug { "MCP_STDIO integration '$configName': invalid config — ${e.message}" }
                return emptyList()
            }

        val connection =
            try {
                McpConnectionPoolHolder.pool.acquire(serverConfig)
            } catch (e: Exception) {
                // The message of a connection failure carries the stderr tail of the server (see StderrTail), which is
                // the server's own words: class names (top and root cause) above DEBUG, full throwable at DEBUG.
                logger.error {
                    "MCP_STDIO integration '$configName': could not connect (${e.classWithRoot()}); " +
                        "enable DEBUG on io.whozoss.agentos.plugins.mcp to see the server output"
                }
                logger.debug(e) { "MCP_STDIO integration '$configName': could not connect" }
                return emptyList()
            }

        if (connection.tools.isEmpty()) {
            logger.warn { "MCP_STDIO integration '$configName': server advertises no tools" }
            return emptyList()
        }

        logger.debug { "MCP_STDIO integration '$configName': providing ${connection.tools.size} tool(s)" }
        return connection.tools.map { McpTool(it, connection, configName) }
    }

    companion object : KLogging() {
        private val CONFIG_SCHEMA: JsonNode =
            jacksonObjectMapper().readTree(
                """
                {
                    "type": "object",
                    "title": "MCP Stdio Server Configuration",
                    "description": "Connects to a local MCP server launched as a child process (stdio transport).",
                    "properties": {
                        "command": {
                            "type": "string",
                            "title": "Command",
                            "description": "Executable to launch (e.g. docker, npx, uvx)."
                        },
                        "args": {
                            "type": "array",
                            "title": "Arguments",
                            "description": "Arguments passed to the command.",
                            "items": { "type": "string" },
                            "default": []
                        },
                        "env": {
                            "type": "object",
                            "title": "Environment Variables",
                            "description": "Environment variables injected into the child process.",
                            "additionalProperties": { "type": "string" },
                            "default": {}
                        },
                        "cwd": {
                            "type": "string",
                            "title": "Working Directory",
                            "description": "Optional working directory for the child process."
                        },
                        "timeoutSeconds": {
                            "type": "integer",
                            "title": "Connection Timeout (seconds)",
                            "description": "Timeout for the initial MCP handshake.",
                            "default": 30,
                            "minimum": 1
                        },
                        "toolCallTimeoutSeconds": {
                            "type": "integer",
                            "title": "Tool Call Timeout (seconds)",
                            "description": "Timeout for individual tool invocations.",
                            "default": 60,
                            "minimum": 1
                        },
                        "idleTimeoutMinutes": {
                            "type": "integer",
                            "title": "Idle Timeout (minutes)",
                            "description": "How long an unused connection stays alive in the pool before eviction.",
                            "default": 10,
                            "minimum": 1
                        }
                    },
                    "required": ["command"],
                    "additionalProperties": false
                }
                """.trimIndent(),
            )
    }
}
