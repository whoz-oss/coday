package io.whozoss.agentos.plugins.google

import io.whozoss.agentos.plugins.google.mcp.McpTransport
import io.whozoss.agentos.plugins.http.net.BoundedBodyReader
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import io.whozoss.agentos.plugins.http.net.UrlCheck
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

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
            // Error bodies and redirect locations are neither read nor exposed: only the status travels on.
            if (response.code != 200) return@use GoogleResponse(response.code, "", ByteArray(0))
            val answer = response.body ?: throw Refusal("UPSTREAM_ERROR")
            val bounded = BoundedBodyReader.read(answer.source(), maxBytes)
            requireGoverned(!bounded.truncated, "LIMIT_EXCEEDED", reason = if (long) "the file is larger than drive.maxDownloadBytes" else null)
            GoogleResponse(response.code, response.header("Content-Type").orEmpty(), bounded.bytes)
        }
    }
}
