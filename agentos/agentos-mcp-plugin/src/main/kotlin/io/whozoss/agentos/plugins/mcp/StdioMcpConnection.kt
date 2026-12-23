package io.whozoss.agentos.plugins.mcp

import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.McpSyncClient
import io.modelcontextprotocol.client.transport.ServerParameters
import io.modelcontextprotocol.client.transport.StdioClientTransport
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest
import io.modelcontextprotocol.spec.McpSchema.Tool
import io.whozoss.agentos.sdk.logging.classWithRoot
import io.whozoss.agentos.sdk.logging.forLog
import io.whozoss.agentos.sdk.logging.warnSafe
import mu.KLogging
import java.time.Duration
import java.time.Instant

/**
 * A live connection to a local MCP server process.
 *
 * Wraps [McpSyncClient] from the MCP Java SDK 2.0. The underlying child process is
 * started when [connect] is called and remains alive until [close] is called.
 *
 * [lastUsed] is updated on every [callTool] invocation. The [McpConnectionPool]
 * uses it to evict idle connections.
 *
 * Instances are created and owned exclusively by [McpConnectionPool].
 */
class StdioMcpConnection(
    private val config: McpServerConfig,
    val configHash: String,
) : PooledMcpConnection {
    private lateinit var client: McpSyncClient
    private lateinit var transport: StdioClientTransport

    /**
     * What the server wrote on stderr (see [StderrTail]). The SDK would log every line at INFO: our handler logs
     * them at DEBUG and keeps the tail for the failure message of a handshake.
     */
    private val stderrTail = StderrTail()

    /** Tools discovered at connect time. Immutable after [connect]. */
    override var tools: List<Tool> = emptyList()
        private set

    override var lastUsed: Instant = Instant.now()
        private set

    /**
     * Starts the child process, connects the MCP client, and discovers available tools.
     *
     * @throws McpConnectionException if the process fails to start or the MCP handshake times out.
     */
    fun connect() {
        require(config.transport == McpTransport.STDIO) {
            "McpConnection only supports stdio transport; HTTP transport is not yet implemented"
        }
        val command = config.command!!
        val connectStart = System.currentTimeMillis()
        // Args may contain credentials: only their count is logged above TRACE.
        logger.debug { "[MCP] Connecting to server: $command (${config.args.size} args)" }
        logger.trace { "[MCP] Full command: $command ${config.args.joinToString(" ")}" }

        val paramsBuilder =
            ServerParameters
                .builder(command)
                .args(config.args)
        if (config.env.isNotEmpty()) {
            paramsBuilder.env(config.env)
        }
        val params = paramsBuilder.build()

        // Fix 5: use CwdAwareStdioClientTransport when cwd is configured
        // The mapper is bound to the plugin class loader: see McpJsonMapperFactory for why the SDK default is unsafe.
        transport =
            if (config.cwd != null) {
                CwdAwareStdioClientTransport(params, McpJsonMapperFactory.mapper, java.io.File(config.cwd))
            } else {
                StdioClientTransport(params, McpJsonMapperFactory.mapper)
            }
        // Must be installed before the transport connects (client.initialize()), or the SDK default logs at INFO.
        transport.setStdErrorHandler { line ->
            logger.debug { "[MCP] stderr: $line" }
            stderrTail.add(line)
        }

        // The MCP SDK provides a single requestTimeout for ALL JSON-RPC calls
        // (initialize, listTools, callTool, ping). We use the max of the two configured
        // timeouts so that tool calls aren't cut short by the (typically shorter)
        // connection timeout. The handshake timeout is enforced separately below.
        //
        // If the SDK ever adds per-request timeouts, this should be revisited:
        // use config.timeoutSeconds for initialize/listTools and
        // config.toolCallTimeoutSeconds for callTool.
        val clientTimeout = maxOf(config.timeoutSeconds, config.toolCallTimeoutSeconds)
        client =
            McpClient
                .sync(transport)
                .jsonSchemaValidator(McpJsonMapperFactory.schemaValidator)
                .requestTimeout(Duration.ofSeconds(clientTimeout))
                .build()

        try {
            val initResult = client.initialize()
            val handshakeMs = System.currentTimeMillis() - connectStart
            logger.info { "[MCP] Connected: ${initResult.serverInfo?.name} ${initResult.serverInfo?.version}" }
            logger.debug { "[MCP] Handshake completed in ${handshakeMs}ms (hash ${configHash.take(8)})" }
        } catch (e: Exception) {
            runCatching { client.closeGracefully() }
            // Above DEBUG: the label, the arg count, the classes and how many stderr lines the server wrote. The lines
            // themselves are the server's own words: they go to the exception shown to the user and to DEBUG.
            logger.warnSafe(e) {
                "[MCP] Handshake failed for '${config.label}' (${config.args.size} args, " +
                    "${stderrTail.lines().size} stderr line(s)); " +
                    "enable DEBUG on io.whozoss.agentos.plugins.mcp to see the server output"
            }
            // Built from the label and the arg count, never from e.message: the SDK's "Failed to start process" text
            // carries the whole command line, args included. The stderr tail is what explains the failure; the cause
            // stays attached for DEBUG diagnostics.
            throw McpConnectionException(
                stderrTail.appendedTo(
                    "Failed to initialise MCP session for command '${config.label}' " +
                        "(${config.args.size} args): ${e.classWithRoot()}",
                ),
                e,
            )
        }

        tools =
            try {
                client.listTools()?.tools ?: emptyList()
            } catch (e: Exception) {
                logger.warnSafe(e) { "[MCP] Could not list tools for '${config.label}'" }
                emptyList()
            }
        logger.debug { "[MCP] Discovered ${tools.size} tool(s)" }
        logger.debug { "[MCP] Tool list: ${tools.map { it.name() }.forLog()}" }
    }

    /**
     * Invokes a tool on the MCP server.
     *
     * @param toolName The name of the MCP tool to call.
     * @param arguments Parsed arguments map (may be empty for no-arg tools).
     * @return The tool result as a plain string on success.
     * @throws McpConnectionException if the underlying transport or JSON-RPC call fails.
     * @throws McpToolErrorException if the MCP server signals a tool-level error
     *   via [McpSchema.CallToolResult.isError]. The exception message carries the
     *   formatted error content so callers can surface it to the agent.
     */
    override fun callTool(
        toolName: String,
        arguments: Map<String, Any?>,
    ): String {
        lastUsed = Instant.now()
        try {
            val safeArguments: Map<String, Any> = arguments.filterValues { it != null }.mapValues { it.value!! }
            val request = CallToolRequest.builder(toolName).arguments(safeArguments).build()
            val result =
                try {
                    client.callTool(request)
                } catch (e: Exception) {
                    throw McpConnectionException("Tool call '$toolName' failed: ${e.message}", e)
                }
            val formatted = McpResultFormatter.format(result)
            return if (result.isError == true) {
                throw McpToolErrorException(toolName, formatted)
            } else {
                formatted
            }
        } finally {
            lastUsed = Instant.now()
        }
    }

    /**
     * Checks whether the underlying process is still alive.
     * Used by the pool before returning an existing connection.
     */
    override fun isAlive(): Boolean {
        val alive = runCatching { client.ping() }.isSuccess
        logger.debug { "[MCP] isAlive check: ${if (alive) "OK" else "FAILED"} (hash ${configHash.take(8)})" }
        return alive
    }

    /**
     * Closes the MCP session and terminates the child process.
     *
     * Uses a bounded wait strategy to avoid blocking the eviction thread indefinitely
     * if the child process ignores SIGTERM:
     * 1. [McpSyncClient.closeGracefully] sends SIGTERM and waits up to 10 s (SDK default).
     * 2. [McpSyncClient.close] is called as a hard fallback — it calls [Process.destroy]
     *    and disposes the transport without waiting.
     *
     * The previous implementation called [StdioClientTransport.awaitForExit] which
     * blocks indefinitely on [Process.waitFor] — a zombie process would deadlock
     * the eviction thread forever.
     *
     * Safe to call multiple times.
     */
    override fun close() {
        val closeStart = System.currentTimeMillis()
        logger.debug { "[MCP] Closing connection (hash ${configHash.take(8)})" }
        // Attempt graceful shutdown: sends JSON-RPC close, SIGTERM, waits up to 10s.
        val graceful = runCatching { client.closeGracefully() }.getOrDefault(false)
        if (!graceful) {
            // Graceful close timed out or threw — force-close the transport.
            // McpSyncClient.close() calls transport.close() which is non-blocking.
            logger.warn { "[MCP] Graceful close failed, forcing shutdown (hash ${configHash.take(8)})" }
            runCatching { client.close() }
        }
        val closeMs = System.currentTimeMillis() - closeStart
        logger.debug { "[MCP] Close completed in ${closeMs}ms (hash ${configHash.take(8)})" }
    }

    companion object : KLogging()
}

/**
 * Fix 5: A [StdioClientTransport] subclass that sets the working directory on the
 * spawned child process.
 *
 * [StdioClientTransport.getProcessBuilder] is `protected` and designed for extension.
 * When [workingDirectory] is non-null it is applied via [ProcessBuilder.directory];
 * otherwise the subclass is a transparent pass-through.
 */
private class CwdAwareStdioClientTransport(
    params: ServerParameters,
    jsonMapper: io.modelcontextprotocol.json.McpJsonMapper,
    private val workingDirectory: java.io.File?,
) : StdioClientTransport(params, jsonMapper) {
    override fun getProcessBuilder(): ProcessBuilder =
        super.getProcessBuilder().apply {
            workingDirectory?.let { directory(it) }
        }
}
