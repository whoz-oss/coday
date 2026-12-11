package io.whozoss.agentos.plugins.google

import io.whozoss.agentos.plugins.google.mcp.McpTransport
import io.whozoss.agentos.plugins.http.net.BoundedBodyReader
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import io.whozoss.agentos.plugins.http.net.UrlCheck
import mu.KotlinLogging
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Diagnostic only, off by default: at DEBUG, a refused MCP call is logged with the JSON-RPC request the plugin sent
 * (never the token, which travels in a header) and the answer of Google. Both may hold user data (an event title, an
 * address): enable it only to investigate, with
 * `logging.level.io.whozoss.agentos.plugins.google.GoogleMcpHttpTransport=DEBUG`.
 */
private val logger = KotlinLogging.logger("io.whozoss.agentos.plugins.google.GoogleMcpHttpTransport")

/**
 * The HTTP side of an MCP server of Google: a POST of one JSON-RPC message to [endpoint], read from the platform
 * connection policy (no host is written in this class), with the same strict client as the REST transport: no
 * redirect, no retry, the public-address policy of the HTTP plugin and a bounded body.
 *
 * What the message says is decided by [io.whozoss.agentos.plugins.google.mcp.McpClient], which builds it and refuses
 * any tool outside the closed list of its service before this transport is called.
 */
internal class GoogleMcpHttpTransport(private val client: okhttp3.OkHttpClient, private val endpoint: String) : McpTransport {
    private companion object {
        const val METADATA_TIMEOUT_SECONDS = 30L
        const val CONTENT_TIMEOUT_SECONDS = 120L
        val JSON = "application/json; charset=utf-8".toMediaType()
        const val ERROR_BODY_BYTES = 16384L
        val STATUS = Regex("\"status\"\\s*:\\s*\"([A-Z][A-Z_]{1,39})\"")
        val FIELD = Regex("\"field\"\\s*:\\s*\"([A-Za-z][A-Za-z0-9_.\\[\\]]{0,79})\"")
        val AUTH_ERROR = Regex("error=\"([a-z_]{1,40})\"")
        val AUTH_ERRORS = setOf("invalid_token", "insufficient_scope", "invalid_request")
        val SCOPES = Regex("scope=\"([^\"]{1,2048})\"")
        val SCOPE_NAME = Regex("https://www\\.googleapis\\.com/auth/[A-Za-z0-9._-]{1,100}")
        val REASON = Regex("\"reason\"\\s*:\\s*\"([A-Z][A-Z_]{1,63})\"")
        /** A JSON-RPC error code (-32768 to -32000): the MCP server refused the message itself, not Google the request. */
        val RPC_CODE = Regex("\"code\"\\s*:\\s*(-32\\d{3})\\b")
    }

    /**
     * What Google says about a refused token (401, 403), reduced to codes an administrator can act on: the OAuth error
     * of `WWW-Authenticate`, the scopes it names, and the `reason` code of the error body. Every value is checked
     * against a fixed shape; the message of Google, the URL and the rest of the body are never kept.
     */
    private fun refusalDetail(response: okhttp3.Response, body: String): String? {
        if (response.code != 400 && response.code != 401 && response.code != 403) return null
        val header = response.header("WWW-Authenticate").orEmpty()
        val error = AUTH_ERROR.find(header)?.groupValues?.get(1)?.takeIf { it in AUTH_ERRORS }
        val scopes = SCOPES.find(header)?.groupValues?.get(1)?.split(' ')?.filter { SCOPE_NAME.matches(it) }.orEmpty()
        val reason = REASON.find(body)?.groupValues?.get(1)
        // A refused request: the error status and the names of the fields Google refuses, never their description.
        val status = if (response.code == 400) STATUS.find(body)?.groupValues?.get(1) else null
        // Or the JSON-RPC code of a message the MCP server refused (arguments outside the schema of the tool...).
        val rpc = if (response.code == 400) RPC_CODE.find(body)?.groupValues?.get(1)?.let { "MCP $it" } else null
        val fields = FIELD.findAll(body).map { it.groupValues[1] }.distinct().take(5).toList()
        val parts = listOfNotNull(error, status, rpc, reason, fields.takeIf { it.isNotEmpty() }?.let { "fields " + it.joinToString(" ") },
            scopes.takeIf { it.isNotEmpty() }?.let { "needs " + it.joinToString(" ") })
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    override fun post(body: String, token: String, maxBytes: Long, long: Boolean): GoogleResponse {
        val url = endpoint.toHttpUrlOrNull()
        requireGoverned(url != null && url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null &&
            url.encodedPath != "/" && OutboundUrlPolicy().validate(url.toString()) is UrlCheck.Ok, "UPSTREAM_ERROR")
        val payload = body.toByteArray(Charsets.UTF_8)
        requireGoverned(payload.size <= GoogleRequest.MAX_REQUEST_BODY_BYTES, "LIMIT_EXCEEDED")
        val request = Request.Builder().url(url!!).header("Authorization", "Bearer $token")
            .header("Accept", "application/json, text/event-stream")
            .post(payload.toRequestBody(JSON)).build()
        val timeout = if (long) CONTENT_TIMEOUT_SECONDS else METADATA_TIMEOUT_SECONDS
        return client.newBuilder().callTimeout(timeout, TimeUnit.SECONDS).build().newCall(request).execute().use { response ->
            // Error bodies and redirect locations are not exposed: only the status and, for a refused token, its codes.
            if (response.code != 200) {
                val error = response.body?.let { answer ->
                    runCatching { String(BoundedBodyReader.read(answer.source(), ERROR_BODY_BYTES).bytes, Charsets.UTF_8) }.getOrNull()
                }.orEmpty()
                logger.debug { "MCP call refused with HTTP ${response.code}. Request: $body Answer: $error" }
                return@use GoogleResponse(response.code, "", ByteArray(0), refusalDetail(response, error))
            }
            val answer = response.body ?: throw Refusal("UPSTREAM_ERROR")
            val bounded = BoundedBodyReader.read(answer.source(), maxBytes)
            requireGoverned(!bounded.truncated, "LIMIT_EXCEEDED", reason = if (long) "the file is larger than drive.maxDownloadBytes" else null)
            GoogleResponse(response.code, response.header("Content-Type").orEmpty(), bounded.bytes)
        }
    }
}
