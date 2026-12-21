package io.whozoss.agentos.plugins.mcp

import java.net.URI
import java.net.URISyntaxException

/**
 * Configuration for a single MCP server, supporting two mutually exclusive transports:
 *
 * **stdio (local)** — launched as a child process:
 * - [command] must be set; [url] must be absent.
 * - [args], [env], [cwd] are stdio-only fields.
 *
 * **HTTP (remote)** — reached over the network:
 * - [url] must be set; [command] must be absent.
 * - [authToken] is the deprecated static Bearer token, used only when no bound Auth Setting
 *   yields a usable credential.
 *
 * The transport in use is determined by [McpServerConfig.transport]:
 * - [McpTransport.STDIO] when [command] is set.
 * - [McpTransport.HTTP] when [url] is set.
 *
 * @property command The executable to launch (stdio transport only).
 * @property args Arguments passed to the command (stdio transport only).
 * @property env Environment variables injected into the child process (stdio transport only).
 * @property cwd Optional working directory for the child process (stdio transport only).
 *   Defaults to the JVM working directory when null.
 * @property url Full URL of the MCP endpoint, path included (HTTP transport only).
 *   Use the URL exactly as documented by the server provider — no path is appended
 *   automatically. Examples: `https://mcp.hubspot.com/` (root endpoint),
 *   `https://mcp.atlassian.net/v1/mcp` (path endpoint).
 * @property authToken Optional static Bearer token sent in the `Authorization` header (HTTP transport only).
 *   Deprecated: bind an Auth Setting to the integration instead; kept as a fallback.
 * @property timeoutSeconds Connection/initialisation timeout in seconds.
 *   Defaults to [DEFAULT_CONNECT_TIMEOUT_SECONDS].
 * @property toolCallTimeoutSeconds Per-tool-call timeout in seconds.
 *   Defaults to [DEFAULT_TOOL_CALL_TIMEOUT_SECONDS].
 * @property idleTimeoutMinutes How long a pooled connection may stay idle (no tool calls)
 *   before the pool evicts and closes it.
 *   Defaults to [DEFAULT_IDLE_TIMEOUT_MINUTES].
 */
data class McpServerConfig(
    // stdio transport
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val cwd: String? = null,
    // HTTP transport
    val url: String? = null,
    val authToken: String? = null,
    // shared
    val timeoutSeconds: Long = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    val toolCallTimeoutSeconds: Long = DEFAULT_TOOL_CALL_TIMEOUT_SECONDS,
    val idleTimeoutMinutes: Long = DEFAULT_IDLE_TIMEOUT_MINUTES,
) {
    val transport: McpTransport
        get() = when {
            command != null -> McpTransport.STDIO
            url != null -> McpTransport.HTTP
            else -> throw IllegalStateException("McpServerConfig has neither 'command' nor 'url' set")
        }

    /**
     * Human-readable identifier for logs and exception messages: the file name of the command for stdio (not its path,
     * which holds the OS user name), the URL reduced to `scheme://host[:port]` for HTTP (no userinfo, path, query or
     * fragment: the path can name a tenant or an account, the rest carries credentials), see [safeUrlLabel].
     * Use it everywhere instead of [url] and [command]; only the connection itself uses the raw values.
     */
    val label: String
        get() = command?.let(::commandFileName) ?: url?.let(::safeUrlLabel) ?: "(unconfigured)"

    /**
     * Safe to log: this config holds secrets ([env] values, [args] that may carry credentials, [authToken]) and paths
     * ([command], [cwd]: the OS user name), so only their shape is shown, in the style of [AuthorizationHeader.toString].
     * Not used by [configHash], which reads the fields explicitly.
     */
    override fun toString(): String =
        "McpServerConfig(command=${command?.let(::commandFileName)}, args=<${args.size}>, env=${env.keys.sorted()}, " +
            "cwd=${if (cwd != null) "<set>" else "null"}, " +
            "url=${url?.let(::safeUrlLabel)}, authToken=${if (authToken != null) "***" else "null"}, " +
            "timeoutSeconds=$timeoutSeconds, toolCallTimeoutSeconds=$toolCallTimeoutSeconds, " +
            "idleTimeoutMinutes=$idleTimeoutMinutes)"
}

/** What [McpServerConfig.label] says of a URL that cannot be parsed: a constant, never a part of the input. */
internal const val INVALID_URL_LABEL = "(invalid url)"

/**
 * The file name of [command], whatever the separator: `/Users/jane.doe/bin/npx` and `C:\\Users\\jane\\npx.cmd` give `npx`
 * and `npx.cmd`. A bare command (`npx`, `docker`) is unchanged. The directory holds the OS user name.
 */
internal fun commandFileName(command: String): String = command.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { command }

/**
 * Reduces [url] to `scheme://host[:port]`: userinfo, path, query and fragment are dropped (the path can name a tenant or
 * an account, the query and the fragment carry credentials). An unparseable URL, or one without scheme or host, gives
 * [INVALID_URL_LABEL].
 */
internal fun safeUrlLabel(url: String): String =
    try {
        val uri = URI(url)
        val scheme = uri.scheme
        val host = uri.host
        when {
            scheme == null || host == null -> INVALID_URL_LABEL
            else -> "$scheme://$host${if (uri.port != -1) ":${uri.port}" else ""}"
        }
    } catch (_: URISyntaxException) {
        INVALID_URL_LABEL
    }

enum class McpTransport { STDIO, HTTP }

const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 30L
const val DEFAULT_TOOL_CALL_TIMEOUT_SECONDS = 60L
const val DEFAULT_IDLE_TIMEOUT_MINUTES = 5L
