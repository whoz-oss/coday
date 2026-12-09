package io.whozoss.agentos.plugins.google

import io.whozoss.agentos.plugins.http.net.HttpClientHolder
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import io.whozoss.agentos.plugins.http.net.BoundedBodyReader
import io.whozoss.agentos.plugins.http.net.UrlCheck
import io.whozoss.agentos.plugins.google.mcp.McpTransport
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** Reuses the HTTP plugin's audited client, DNS policy and bounded reader, never its OpenAPI proxy. */
internal object GoogleNetwork {
    private var holder: HttpClientHolder? = null

    /** The only origin a transport talks to is the one the host's connection policy allows, given per call. */
    fun transport(origin: String): GoogleTransport = GoogleHttpTransport(checkNotNull(holder).client, origin)

    /** The MCP server of one service, at the endpoint the host's connection policy gives, per call. */
    fun mcpTransport(endpoint: String): McpTransport = GoogleMcpHttpTransport(checkNotNull(holder).client, endpoint)
    @Synchronized fun start() { if (holder == null) holder = HttpClientHolder(OutboundUrlPolicy()) }
    @Synchronized fun stop() { holder?.shutdown(); holder = null }
}

/**
 * [origin] is `https://host[:port]`, read from the platform connection policy: no host is written in this class.
 *
 * Each method has its own fixed route set. A GET reads; a POST with a JSON body exists for exactly two routes, the
 * creation of a Gmail draft and of a Calendar event. A multipart upload ([GoogleRequest.upload]) exists for exactly
 * two Drive routes: POST creates a file, PATCH replaces the content (and the name) of one file, always with
 * `uploadType=multipart` and a fixed set of query parameters, so `addParents`/`removeParents` (a move) can never be
 * sent. Sending mail (`drafts/send`, `messages/send`), deleting, copying and permissions have no route here, so no
 * argument and no other code path of the plugin can reach them. The client neither retries nor follows redirects
 * (see [HttpClientHolder]), so a write is sent at most once.
 */
internal class GoogleHttpTransport(private val client: okhttp3.OkHttpClient, private val origin: String) : GoogleTransport {
    private companion object {
        const val METADATA_TIMEOUT_SECONDS = 20L
        const val CONTENT_TIMEOUT_SECONDS = 120L
        const val ID = "[A-Za-z0-9_@.+-]{1,254}"
        val READ_ROUTES = Regex("/drive/v3/files(?:/$ID(?:/export)?)?|/calendar/v3/calendars/$ID/events(?:/$ID)?|/gmail/v1/users/me/(?:profile|messages(?:/$ID)?|drafts(?:/$ID)?)")
        val WRITE_ROUTES = Regex("/gmail/v1/users/me/drafts|/calendar/v3/calendars/$ID/events")
        val UPLOAD_CREATE_ROUTES = Regex("/upload/drive/v3/files")
        val UPLOAD_UPDATE_ROUTES = Regex("/upload/drive/v3/files/$ID")
        /** The only query parameters of an upload: no `addParents`, `removeParents`, `keepRevisionForever`... */
        val UPLOAD_QUERY = setOf("uploadType", "supportsAllDrives", "fields")
        val MULTIPART = Regex("multipart/related; boundary=[A-Za-z0-9-]{1,70}")
        val JSON = "application/json; charset=utf-8".toMediaType()
    }

    override fun send(request: GoogleRequest, token: String): GoogleResponse {
        val upload = request.upload
        val routes = if (upload != null) {
            when (request.method) {
                GoogleMethod.POST -> UPLOAD_CREATE_ROUTES
                GoogleMethod.PATCH -> UPLOAD_UPDATE_ROUTES
                GoogleMethod.GET -> null
            }
        } else {
            when (request.method) {
                GoogleMethod.GET -> READ_ROUTES
                GoogleMethod.POST -> WRITE_ROUTES
                GoogleMethod.PATCH -> null
            }
        }
        requireGoverned(routes != null && routes.matches(request.path) && request.path.split('/').none { it == "." || it == ".." }, "UNSUPPORTED")
        // A body travels with a write and only with it, one kind of body at a time; a write is never a file download.
        requireGoverned(upload == null || request.jsonBody == null, "UNSUPPORTED")
        requireGoverned((request.method != GoogleMethod.GET) == (request.jsonBody != null || upload != null), "UNSUPPORTED")
        requireGoverned(request.method == GoogleMethod.GET || !request.content, "UNSUPPORTED")
        if (upload != null) {
            requireGoverned(MULTIPART.matches(upload.contentType) && request.query["uploadType"] == "multipart" &&
                request.query.keys.all { it in UPLOAD_QUERY }, "UNSUPPORTED")
            requireGoverned(upload.bytes.size <= GoogleRequest.MAX_UPLOAD_REQUEST_BYTES, "LIMIT_EXCEEDED")
        }
        val payload = request.jsonBody?.toByteArray(Charsets.UTF_8)
        requireGoverned(payload == null || payload.size <= GoogleRequest.MAX_REQUEST_BODY_BYTES, "LIMIT_EXCEEDED")
        val base = origin.toHttpUrlOrNull()
        requireGoverned(base != null && base.isHttps && base.encodedPath == "/" && base.username.isEmpty() && base.password.isEmpty(), "UPSTREAM_ERROR")
        val builder = base!!.newBuilder()
        request.path.removePrefix("/").split('/').forEach { builder.addPathSegment(it) }
        request.query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        val url = builder.build()
        requireGoverned(url.scheme == "https" && url.host == base.host && url.port == base.port && url.username.isEmpty() && url.password.isEmpty() && OutboundUrlPolicy().validate(url.toString()) is UrlCheck.Ok, "UPSTREAM_ERROR")
        // A content request (export, alt=media) takes any type and gets the time a large file needs; a metadata
        // request, and every write, takes JSON only.
        // An upload gets the time of a file too, and its answer is JSON metadata.
        val timeout = if (request.content || upload != null) CONTENT_TIMEOUT_SECONDS else METADATA_TIMEOUT_SECONDS
        val http = Request.Builder().url(url).header("Authorization", "Bearer $token")
            .header("Accept", if (request.content) "*/*" else "application/json")
        val body = payload?.toRequestBody(JSON) ?: upload?.let { it.bytes.toRequestBody(it.contentType.toMediaType()) }
        when (request.method) {
            GoogleMethod.GET -> http.get()
            GoogleMethod.POST -> http.post(body!!)
            GoogleMethod.PATCH -> http.patch(body!!)
        }
        val call = client.newBuilder().callTimeout(timeout, TimeUnit.SECONDS).build().newCall(http.build())
        return call.execute().use { response ->
            // Error bodies and redirect locations are neither read nor exposed: only the status travels on.
            if (response.code != 200) return@use GoogleResponse(response.code, "", ByteArray(0))
            val body = response.body ?: throw Refusal("UPSTREAM_ERROR")
            val bounded = BoundedBodyReader.read(body.source(), request.maxBytes)
            requireGoverned(!bounded.truncated, "LIMIT_EXCEEDED",
                reason = if (request.content) "the file is larger than drive.maxDownloadBytes" else null)
            GoogleResponse(response.code, response.header("Content-Type").orEmpty(), bounded.bytes)
        }
    }
}
