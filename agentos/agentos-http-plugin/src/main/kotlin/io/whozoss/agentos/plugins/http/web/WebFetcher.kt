package io.whozoss.agentos.plugins.http.web

import io.whozoss.agentos.plugins.http.HttpApiErrors
import io.whozoss.agentos.plugins.http.net.BoundedBodyReader
import io.whozoss.agentos.plugins.http.net.DisallowedAddressException
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import io.whozoss.agentos.plugins.http.net.UrlCheck
import io.whozoss.agentos.plugins.http.net.executeCancellable
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.time.Duration.Companion.seconds

/** Outcome of [WebFetcher.fetch]. */
sealed interface WebFetchResult {
    /**
     * @property bytes The body, at most `maxResponseBytes` long.
     * @property truncated True when the server sent more than [bytes].
     * @property host The host the body came from, after the redirects.
     */
    class Page(
        val bytes: ByteArray,
        val charset: Charset,
        val contentType: MediaType?,
        val truncated: Boolean,
        val status: Int,
        val redirects: Int,
        val host: String,
    ) : WebFetchResult

    /** Nothing was returned; [message] is safe to show to the model and never echoes a URL or a body. */
    class Refused(val errorType: String, val message: String) : WebFetchResult
}

/**
 * Fetches one web page for the `WEB_FETCH` tool: a GET that follows the redirects by hand so that every hop is
 * checked like the first URL.
 *
 * - each URL, the first one and every `Location` after it, is validated by the [OutboundUrlPolicy] and must be
 *   reachable by the allowlists (the one of the integration and the platform one, when they restrict);
 * - a redirect from https to http is refused, and so is any redirect beyond `maxRedirects`;
 * - the addresses connected to are the ones [io.whozoss.agentos.plugins.http.net.PolicyDns] checked, and the client is
 *   expected to keep no idle connection, so each hop resolves its host again;
 * - the body is read with a byte cap, only for an accepted content type, and the whole fetch has a time budget.
 *
 * No header is carried from one hop to the next and none is taken from the caller. Every message of a [WebFetchResult.Refused]
 * is fixed text or a host name: a URL (query string included), a response body or an exception message never reaches it.
 *
 * @param client Client of the plugin (policy DNS, no redirect); the timeouts of [config] are applied to a copy.
 */
class WebFetcher(
    client: OkHttpClient,
    private val policy: OutboundUrlPolicy,
    private val config: WebFetchConfig,
    private val integrationDomains: DomainAllowlist,
    private val platformDomains: DomainAllowlist,
) {

    private val http: OkHttpClient = derive(client, config)

    private sealed interface Hop {
        class Redirect(val location: String) : Hop
        class Body(val bytes: ByteArray, val charset: Charset, val contentType: MediaType?, val truncated: Boolean, val status: Int) : Hop
        class Failed(val refused: WebFetchResult.Refused) : Hop
    }

    private sealed interface Admission {
        class Yes(val url: HttpUrl) : Admission
        class No(val refused: WebFetchResult.Refused) : Admission
    }

    suspend fun fetch(url: String): WebFetchResult =
        withTimeoutOrNull(config.timeoutSeconds.seconds) { follow(url) }
            ?: refused(WebFetchErrors.TIMEOUT, "the fetch did not finish within ${config.timeoutSeconds} seconds")

    private suspend fun follow(start: String): WebFetchResult {
        var current = when (val admission = admit(start, subject = "the URL")) {
            is Admission.Yes -> admission.url
            is Admission.No -> return admission.refused
        }
        for (index in 0..config.maxRedirects) {
            val hop = try {
                http.newCall(request(current)).executeCancellable { readHop(it) }
            } catch (e: IOException) {
                return transportFailure(e)
            }
            when (hop) {
                is Hop.Failed -> return hop.refused
                is Hop.Body -> return page(hop, redirects = index, host = current.host)
                is Hop.Redirect -> {
                    if (index == config.maxRedirects) break
                    current = when (val next = nextHop(current, hop.location)) {
                        is Admission.Yes -> next.url
                        is Admission.No -> return next.refused
                    }
                }
            }
        }
        return refused(HttpApiErrors.URL_POLICY_REJECTED, "more than ${config.maxRedirects} redirects")
    }

    /** The URL a `Location` leads to, if the redirect may be followed. */
    private fun nextHop(current: HttpUrl, location: String): Admission {
        val target = current.resolve(location)
            ?: return Admission.No(refused(WebFetchErrors.REDIRECT_REFUSED, "the redirect target is not a valid URL"))
        if (current.isHttps && !target.isHttps) {
            return Admission.No(refused(WebFetchErrors.REDIRECT_REFUSED, "refusing a redirect from https to http"))
        }
        return admit(target.toString(), subject = "the redirect target")
    }

    private fun admit(url: String, subject: String): Admission {
        // The client's own normal form first (spaces and other characters a model writes raw become escapes), so that a
        // URL the client accepts is not refused by the stricter java.net.URI parser of the policy. What the client cannot
        // read is checked as written, for the reason the policy gives.
        val candidate = url.toHttpUrlOrNull()?.toString() ?: url
        when (val check = policy.validate(candidate)) {
            is UrlCheck.Rejected ->
                return Admission.No(refused(HttpApiErrors.URL_POLICY_REJECTED, "$subject ${check.reason}"))
            is UrlCheck.Ok -> Unit
        }
        val parsed = candidate.toHttpUrlOrNull()
            ?: return Admission.No(refused(HttpApiErrors.URL_POLICY_REJECTED, "$subject is not a valid URL"))
        if (!integrationDomains.permits(parsed.host) || !platformDomains.permits(parsed.host)) {
            return Admission.No(
                refused(WebFetchErrors.DOMAIN_NOT_ALLOWED, "host '${parsed.host}' is not in the allowed domains"),
            )
        }
        return Admission.Yes(parsed)
    }

    private fun request(url: HttpUrl): Request =
        Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept", ACCEPT)
            .build()

    /** Runs on an OkHttp thread, inside the response: reads the status, then at most the allowed bytes. */
    private fun readHop(response: Response): Hop {
        val status = response.code
        if (status in REDIRECT_STATUSES) {
            val location = response.header("Location")
            return if (location.isNullOrBlank()) {
                Hop.Failed(refused(WebFetchErrors.REDIRECT_REFUSED, "the server answered a redirect without a target"))
            } else {
                Hop.Redirect(location)
            }
        }
        if (status !in 200..299) return Hop.Failed(statusFailure(status))
        val body = response.body ?: return Hop.Body(ByteArray(0), Charsets.UTF_8, null, truncated = false, status = status)
        val mediaType = body.contentType()
        if (!isAcceptable(mediaType)) {
            val label = mediaType?.let { "${it.type}/${it.subtype}" }
            return Hop.Failed(refused(WebFetchErrors.CONTENT_TYPE_REFUSED, "the content type '$label' is not supported"))
        }
        val bounded = BoundedBodyReader.read(body.source(), config.maxResponseBytes)
        return Hop.Body(bounded.bytes, mediaType?.charset(Charsets.UTF_8) ?: Charsets.UTF_8, mediaType, bounded.truncated, status)
    }

    private fun page(hop: Hop.Body, redirects: Int, host: String): WebFetchResult.Page =
        WebFetchResult.Page(hop.bytes, hop.charset, hop.contentType, hop.truncated, hop.status, redirects, host)

    private fun statusFailure(status: Int): WebFetchResult.Refused =
        when (status) {
            HTTP_TOO_MANY_REQUESTS -> refused(HttpApiErrors.RATE_LIMITED, "the server answered HTTP 429 (too many requests)")
            in SERVER_ERRORS -> refused(HttpApiErrors.HTTP_SERVER_ERROR, "the server answered HTTP $status")
            else -> refused(HttpApiErrors.HTTP_CLIENT_ERROR, "the server answered HTTP $status")
        }

    /** Maps a transport failure by its class: the exception message can echo the URL, so it is never used. */
    private fun transportFailure(e: IOException): WebFetchResult.Refused {
        val causes = generateSequence<Throwable>(e) { it.cause }.take(MAX_CAUSES).toList()
        return when {
            causes.any { it is DisallowedAddressException } ->
                refused(HttpApiErrors.URL_POLICY_REJECTED, "the host resolves to an address that is not allowed")
            e is UnknownHostException -> refused(HttpApiErrors.TRANSPORT_ERROR, "the host could not be resolved")
            e is InterruptedIOException -> refused(WebFetchErrors.TIMEOUT, "the server did not answer in time")
            e is SSLException -> refused(HttpApiErrors.TRANSPORT_ERROR, "the TLS handshake failed")
            else -> refused(HttpApiErrors.TRANSPORT_ERROR, "the request failed (${e::class.simpleName})")
        }
    }

    private fun refused(errorType: String, message: String) = WebFetchResult.Refused(errorType, message)

    companion object {
        private const val USER_AGENT = "AgentOS-WEB_FETCH/1"
        private const val ACCEPT = "text/html, application/xhtml+xml, text/markdown, text/plain, application/json, application/xml;q=0.9, */*;q=0.1"
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private const val MAX_CAUSES = 5
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private val SERVER_ERRORS = 500..599

        /** A copy of [client] with the timeouts of [config]; it never follows a redirect nor retries. */
        internal fun derive(client: OkHttpClient, config: WebFetchConfig): OkHttpClient =
            client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(config.connectTimeoutSeconds.toLong(), TimeUnit.SECONDS)
                .readTimeout(config.readTimeoutSeconds.toLong(), TimeUnit.SECONDS)
                .callTimeout(config.timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .build()

        /**
         * Content types a page can be read as: any text type, JSON and XML (and the `+json` / `+xml` suffixes), and an
         * answer without a content type, which is read as text. Images, archives, PDFs and the like are refused.
         */
        internal fun isAcceptable(mediaType: MediaType?): Boolean =
            when {
                mediaType == null -> true
                mediaType.type == "text" -> true
                mediaType.type != "application" -> false
                else -> mediaType.subtype in TEXT_APPLICATION_TYPES ||
                    mediaType.subtype.endsWith("+json") ||
                    mediaType.subtype.endsWith("+xml")
            }

        private val TEXT_APPLICATION_TYPES = setOf("json", "xml", "xhtml+xml")
    }
}
