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
 * 2. Resolves the Auth Setting bound to the integration, if any ([McpStdioAuth]), into environment variables
 *    of the server process.
 * 3. Acquires a (possibly cached) [StdioMcpConnection] from the pool.
 * 4. Returns one [McpTool] per tool advertised by the MCP server.
 *
 * The pool ensures the underlying child process is started at most once per
 * unique server configuration and injected credential, regardless of how many agent runs are active.
 */
@Extension
class McpToolProvider internal constructor(
    private val pool: McpConnectionPool,
) : ToolPlugin {
    /** PF4J instantiates extensions without argument: they share the pool of the plugin. */
    constructor() : this(McpConnectionPoolHolder.pool)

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
                logger.error { "MCP_STDIO integration '$configName': invalid config — ${e.message}" }
                return emptyList()
            }

        val credentialEnv: Map<String, String> =
            when (val auth = McpStdioAuth.resolve(configName, context)) {
                is McpStdioAuth.None -> emptyMap()

                is McpStdioAuth.Refused -> {
                    logger.warn { "MCP_STDIO integration '$configName': no tools, ${auth.reason}" }
                    return emptyList()
                }

                is McpStdioAuth.Variables -> {
                    val clash = serverConfig.env.keys intersect auth.values.keys
                    if (clash.isNotEmpty()) {
                        logger.warn {
                            "MCP_STDIO integration '$configName': Auth Setting variable(s) ${clash.sorted()} " +
                                "override the same name(s) in 'env'"
                        }
                    }
                    logger.info { "MCP_STDIO integration '$configName': auth=$auth" }
                    auth.values
                }
            }

        val connection =
            try {
                pool.acquire(serverConfig, credentialEnv)
            } catch (e: Exception) {
                logger.error { "MCP_STDIO integration '$configName': could not connect — ${e.message}" }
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
                    "description": "Connects to a local MCP server launched as a child process (stdio transport). When an Auth Setting is bound to the integration (authSettingName), the server process receives its secret as an environment variable named after the setting, resolved for the user running the case: <NAME> holds the API key, bearer token or BASIC_AUTH password, <NAME>_USERNAME the BASIC_AUTH username. It overrides a same-name entry of 'env'. The setting name must be a valid, non-reserved environment variable name (PATH, HOME, LD_*... are reserved). OAuth settings are not supported. If the setting yields no credential, the integration provides no tools.",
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
                            "description": "Environment variables injected into the child process. A bound Auth Setting overrides a variable of the same name.",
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
