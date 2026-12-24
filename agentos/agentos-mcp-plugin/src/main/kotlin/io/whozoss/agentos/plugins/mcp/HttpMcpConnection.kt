package io.whozoss.agentos.plugins.mcp

import io.modelcontextprotocol.client.McpClient
import io.modelcontextprotocol.client.McpSyncClient
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest
import io.modelcontextprotocol.spec.McpSchema.Tool
import io.whozoss.agentos.sdk.logging.classWithRoot
import io.whozoss.agentos.sdk.logging.cutForLog
import io.whozoss.agentos.sdk.logging.infoSafe
import io.whozoss.agentos.sdk.logging.warnSafe
import mu.KLogging
import java.net.http.HttpRequest
import java.time.Duration

/**
 * A live connection to a remote MCP server over Streamable HTTP.
 *
 * Unlike [StdioMcpConnection], HTTP connections are NOT pooled — each instance is
 * created per agent run and closed after tool resolution. The [CredentialProvider]
 * supplies per-user credentials, making connection sharing across users unsafe.
 *
 * Uses [HttpClientStreamableHttpTransport] from the MCP Java SDK 2.0.
 *
 * The URL from [McpServerConfig.url] is automatically split into base URI and endpoint
 * path to work around the MCP Java SDK's `URI.resolve` behavior. The endpoint is **always**
 * set explicitly — the SDK's implicit default `/mcp` is never used:
 *
 * - URL with a meaningful path (e.g. `https://mcp.atlassian.com/v1/mcp`): the path is
 *   extracted as the explicit endpoint (`/v1/mcp`), and the origin becomes the base URI.
 * - URL with no path or root path (e.g. `https://mcp.hubspot.com` or
 *   `https://mcp.hubspot.com/`): the endpoint is set to `"/"` so the server root is hit.
 *
 * This matters because the default `/mcp` is not universal: HubSpot exposes the MCP
 * endpoint at the root (`/`), while Atlassian uses `/v1/mcp`.
 */
class HttpMcpConnection(
    private val config: McpServerConfig,
) : McpConnectionPort {
    private lateinit var client: McpSyncClient

    override var tools: List<Tool> = emptyList()
        private set

    /**
     * Connects to the remote MCP server, performs the MCP handshake, and discovers tools.
     *
     * Header injection uses [HttpClientStreamableHttpTransport.Builder.requestBuilder]:
     * a pre-configured [HttpRequest.Builder] with the `Authorization` header is passed to
     * the transport. The builder is copied internally on every request, so the header
     * is applied consistently across all JSON-RPC calls (initialize, listTools, callTool).
     *
     * @param authorization Optional `Authorization` header (Bearer or Basic). When non-null,
     *   its [AuthorizationHeader.headerValue] is injected via a pre-configured [HttpRequest.Builder].
     *   Sending it over plain `http` exposes the credential in cleartext and is logged as a warning
     *   (this covers bound credentials; [McpConfigParser] already warns for a static `authToken`).
     * @throws McpConnectionException if the HTTP connection, the MCP handshake or the tool listing fails.
     *   A handshake that declares no tools capability is not a failure: the connection opens with no tools.
     *   On an HTTP authorization refusal (401, 403) the message carries the status, the `WWW-Authenticate` challenge
     *   and the message of the root cause, for the DEBUG side only: that text comes from the remote server.
     */
    fun connect(authorization: AuthorizationHeader? = null) {
        require(config.transport == McpTransport.HTTP) {
            "HttpMcpConnection requires HTTP transport config"
        }
        val url = config.url!!
        // Logs and exception messages use the label (urlForLog: path, query and fragment masked), never the raw url.
        val label = config.label
        logger.info { "[MCP-HTTP] Connecting to server: $label" }

        val clientTimeout = maxOf(config.timeoutSeconds, config.toolCallTimeoutSeconds)

        // The MCP Java SDK appends a default endpoint path ("/mcp") to the base URI.
        // When the configured URL already includes the full MCP path (e.g. ends with
        // "/mcp" or "/mcp/authv2"), we must split it into base + endpoint to prevent
        // the SDK from producing a wrong URL like "https://host/v1/mcp" → "https://host/mcp".
        // URI.resolve("/mcp") replaces the entire path — it does NOT append.
        val (baseUrl, endpoint) = splitMcpUrl(url)
        logger.infoSafe(detail = { "endpoint=$endpoint" }) { "[MCP-HTTP] Resolved server $label" }

        val transportBuilder = HttpClientStreamableHttpTransport
            .builder(baseUrl)
            // Bound to the plugin class loader: see McpJsonMapperFactory for why the SDK default is unsafe.
            .jsonMapper(McpJsonMapperFactory.mapper)
            .also { if (endpoint != null) it.endpoint(endpoint) }
            .connectTimeout(Duration.ofSeconds(config.timeoutSeconds))

        // Inject the Authorization header via a pre-configured request builder.
        // The transport copies this builder for each request, so the header is applied
        // to every JSON-RPC call without needing a per-request customizer.
        if (authorization != null) {
            warnIfCleartext(url)
            transportBuilder.requestBuilder(
                HttpRequest.newBuilder().header("Authorization", authorization.headerValue())
            )
        }

        val transport = transportBuilder.build()

        client = McpClient
            .sync(transport)
            .jsonSchemaValidator(McpJsonMapperFactory.schemaValidator)
            .requestTimeout(Duration.ofSeconds(clientTimeout))
            .build()

        val initResult = try {
            client.initialize()
        } catch (e: Exception) {
            runCatching { client.closeGracefully() }
            // The class of the failure and of its root (a timeout, a refused connection) is what diagnoses it above DEBUG; the
            // caller (ToolResolverService) logs it. The message keeps the SDK words for the user, the URL scrubbed.
            throw McpConnectionException(
                "Failed to initialise MCP HTTP session for '$label' (${e.classWithRoot()}): ${e.message.scrubbed(url, label)}" +
                    e.httpFailureDetail(url, label).asSuffix(),
                e,
            )
        }
        logger.info { "[MCP-HTTP] Connected: ${initResult.serverInfo?.name} ${initResult.serverInfo?.version}" }

        // A server that declared no tools capability makes the SDK answer tools/list with an error of its own.
        // That is a server without tools, not a connection that failed: treating it as one would warn the user
        // on every message for a server answering exactly as it is configured to.
        if (initResult.capabilities?.tools == null) {
            logger.warnSafe(detail = { "server url: $url" }) { "[MCP-HTTP] Server '$label' does not advertise the tools capability" }
            return
        }

        // A failed listing is a failed connection, not an empty tool list: an OAuth server reached without a token
        // can accept the handshake and refuse tools/list, and "no tools" would hide that from the agent and the user.
        tools = try {
            client.listTools()?.tools ?: emptyList()
        } catch (e: Exception) {
            runCatching { client.closeGracefully() }
            throw McpConnectionException(
                "Failed to list the tools of MCP HTTP server '$label' (${e.classWithRoot()}): ${e.message.scrubbed(url, label)}" +
                    e.httpFailureDetail(url, label).asSuffix(),
                e,
            )
        }
        logger.info { "[MCP-HTTP] Discovered ${tools.size} tool(s)" }
    }

    override fun callTool(toolName: String, arguments: Map<String, Any?>): String {
        try {
            val safeArguments: Map<String, Any> = arguments.filterValues { it != null }.mapValues { it.value!! }
            val request = CallToolRequest.builder(toolName)
                .arguments(safeArguments)
                .build()
            val result = try {
                client.callTool(request)
            } catch (e: Exception) {
                // connect() succeeded, so the url is set
                val url = config.url!!
                throw McpConnectionException(
                    "Tool call '$toolName' failed (${e.classWithRoot()}): ${e.message.scrubbed(url, config.label)}" +
                        e.httpFailureDetail(url, config.label).asSuffix(),
                    e,
                )
            }
            val formatted = McpResultFormatter.format(result)
            return if (result.isError == true) {
                throw McpToolErrorException(toolName, formatted)
            } else {
                formatted
            }
        } catch (e: McpToolErrorException) {
            throw e
        } catch (e: McpConnectionException) {
            throw e
        } catch (e: Exception) {
            throw McpConnectionException("Unexpected error calling tool '$toolName': ${e.message}", e)
        }
    }

    /**
     * Closes the MCP HTTP session gracefully.
     * Safe to call multiple times — failures on close are swallowed.
     */
    override fun close() {
        logger.debug { "[MCP-HTTP] Closing connection to ${config.label}" }
        runCatching { client.closeGracefully() }
            .onFailure { runCatching { client.close() } }
    }

    private fun warnIfCleartext(url: String) {
        val uri = java.net.URI.create(url)
        if (uri.scheme.equals("http", ignoreCase = true)) {
            logger.warn { "[MCP-HTTP] Sending credentials over cleartext http to '${uri.host}' — use https" }
        }
    }

    companion object : KLogging() {
        /**
         * [this] with every occurrence of the raw [url] replaced by its safe [label]: an SDK or JDK exception message
         * can echo the request URI, query string included. The message is otherwise kept as is.
         */
        private fun String?.scrubbed(url: String, label: String): String? = this?.replace(url, label)

        /** [this] as a suffix of an exception message: `"; "` then itself, or nothing when empty. */
        private fun String.asSuffix(): String = if (isEmpty()) "" else "; $this"

        /**
         * What the message of [this] failure lacks to diagnose it, for the DEBUG side only (the text comes from the remote
         * server): the HTTP status and the `WWW-Authenticate` challenge of an authorization refusal, then the message of
         * the root cause. Empty when there is nothing to add. Bounded and scrubbed of the raw [url] like the rest of the
         * message.
         *
         * Never reads the request snapshot of the SDK exception: it holds our `Authorization` header. Only the status and
         * the `WWW-Authenticate` values of the response are read.
         */
        internal fun Throwable.httpFailureDetail(url: String, label: String): String {
            val chain = generateSequence(this) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
            val parts = mutableListOf<String>()

            chain.filterIsInstance<McpHttpClientTransportAuthorizationException>().firstOrNull()?.responseInfo?.let { response ->
                val challenge = response.headers().allValues("WWW-Authenticate")
                parts +=
                    if (challenge.isEmpty()) {
                        "HTTP ${response.statusCode()}, no WWW-Authenticate header"
                    } else {
                        "HTTP ${response.statusCode()}, WWW-Authenticate: ${challenge.joinToString(", ")}"
                    }
            }

            val root = chain.last()
            if (root !== this && !root.message.isNullOrBlank() && root.message != message) {
                parts += "root cause: ${root.message}"
            }

            return parts.joinToString("; ").scrubbed(url, label)!!.cutForLog()
        }

        private const val MAX_CAUSE_DEPTH = 10

        /**
         * Splits a full MCP URL into (baseUrl, endpoint) for the MCP Java SDK.
         *
         * The SDK's [HttpClientStreamableHttpTransport] resolves the final request URI as
         * `URI.resolve(baseUri, endpoint)`. Because `endpoint` defaults to `"/mcp"` (an
         * absolute path), `URI.resolve` **replaces** the entire base path rather than
         * appending. For example:
         *
         *   baseUri = "https://mcp.atlassian.com/v1/mcp"
         *   endpoint = "/mcp"
         *   resolved = "https://mcp.atlassian.com/mcp"  ← WRONG
         *
         * To prevent this, we always split the URL into origin (scheme + authority) and
         * an explicit endpoint path, so the SDK's implicit default `"/mcp"` never applies.
         *
         * The SDK's default is not universal: HubSpot exposes MCP at the root (`/`),
         * while Atlassian uses `/v1/mcp`. Letting the SDK silently fall back to `/mcp`
         * would make root-endpoint servers unreachable.
         *
         * @return a pair of (origin, endpoint) where:
         *   - `origin` is always `scheme://authority` (port preserved when explicit)
         *   - `endpoint` is the path from the URL, or `"/"` when the URL has no path
         *     (the second element is typed as [String?] but is never null in practice)
         */
        internal fun splitMcpUrl(url: String): Pair<String, String?> {
            val uri = java.net.URI.create(url)
            val origin = "${uri.scheme}://${uri.authority}"
            val path = uri.path
            // Always set an explicit endpoint so the SDK's implicit "/mcp" default never applies.
            // Root-only URLs (empty path or bare "/") get endpoint="/" to target the server root.
            return if (!path.isNullOrBlank() && path != "/") {
                Pair(origin, path)
            } else {
                Pair(origin, "/")
            }
        }
    }
}
