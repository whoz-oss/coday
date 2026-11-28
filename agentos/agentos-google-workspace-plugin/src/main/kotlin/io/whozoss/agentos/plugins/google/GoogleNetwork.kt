package io.whozoss.agentos.plugins.google

import io.whozoss.agentos.plugins.http.net.HttpClientHolder
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import io.whozoss.agentos.plugins.http.net.BoundedBodyReader
import io.whozoss.agentos.plugins.http.net.UrlCheck
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Reuses the HTTP plugin's audited client, DNS policy and bounded reader, never its OpenAPI proxy. */
internal object GoogleNetwork {
    private var holder: HttpClientHolder? = null

    /** The only origin a transport talks to is the one the host's connection policy allows, given per call. */
    fun transport(origin: String): GoogleTransport = GoogleHttpTransport(checkNotNull(holder).client, origin)
    @Synchronized fun start() { if (holder == null) holder = HttpClientHolder(OutboundUrlPolicy()) }
    @Synchronized fun stop() { holder?.shutdown(); holder = null }
}

/** [origin] is `https://host[:port]`, read from the platform connection policy: no host is written in this class. */
internal class GoogleHttpTransport(private val client: okhttp3.OkHttpClient, private val origin: String) : GoogleTransport {
    override fun get(request: GoogleRequest, token: String): GoogleResponse {
        val id = "[A-Za-z0-9_@.+-]{1,254}"
        val allowedPath = Regex("/drive/v3/files(?:/$id(?:/export)?)?|/calendar/v3/calendars/$id/events(?:/$id)?|/gmail/v1/users/me/(?:profile|messages(?:/$id)?)")
        requireGoverned(allowedPath.matches(request.path) && request.path.split('/').none { it == "." || it == ".." }, "UNSUPPORTED")
        val base = origin.toHttpUrlOrNull()
        requireGoverned(base != null && base.isHttps && base.encodedPath == "/" && base.username.isEmpty() && base.password.isEmpty(), "UPSTREAM_ERROR")
        val builder = base!!.newBuilder()
        request.path.removePrefix("/").split('/').forEach { builder.addPathSegment(it) }
        request.query.forEach { (key, value) -> builder.addQueryParameter(key, value) }
        val url = builder.build()
        requireGoverned(url.scheme == "https" && url.host == base.host && url.port == base.port && url.username.isEmpty() && url.password.isEmpty() && OutboundUrlPolicy().validate(url.toString()) is UrlCheck.Ok, "UPSTREAM_ERROR")
        val call = client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build().newCall(
            Request.Builder().url(url).get().header("Authorization", "Bearer $token").header("Accept", "application/json, text/plain").build())
        return call.execute().use { response ->
            // Error bodies and redirect locations are neither read nor exposed: only the status travels on.
            if (response.code != 200) return@use GoogleResponse(response.code, "", "")
            val body = response.body ?: throw Refusal("UPSTREAM_ERROR")
            val bounded = BoundedBodyReader.read(body.source(), 262144)
            requireGoverned(!bounded.truncated, "LIMIT_EXCEEDED")
            GoogleResponse(response.code, response.header("Content-Type").orEmpty(), bounded.bytes.toString(Charsets.UTF_8))
        }
    }
}
