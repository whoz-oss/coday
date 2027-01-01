package io.whozoss.agentos.plugins.http.web

/**
 * Configuration of one `WEB_FETCH` integration.
 *
 * Every key has a safe default, so an empty configuration is valid: any public https host can be fetched within the
 * bounds below.
 *
 * @property allowedDomains Exact hosts or `*.` wildcards. When not empty, only matching hosts are reachable, redirect
 *   targets included. Empty means any public host. A platform list, when set, applies on top of this one.
 * @property maxRedirects Redirects followed by hand, each target checked like the first URL.
 * @property maxResponseBytes Bytes of response body read; the rest is not downloaded.
 * @property timeoutSeconds Budget of the whole fetch, redirects included.
 * @property connectTimeoutSeconds Budget of one TCP connection.
 * @property readTimeoutSeconds Longest wait for the server between two reads.
 */
data class WebFetchConfig(
    val allowedDomains: List<String> = emptyList(),
    val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
    val maxResponseBytes: Long = DEFAULT_MAX_RESPONSE_BYTES,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val connectTimeoutSeconds: Int = DEFAULT_CONNECT_TIMEOUT_SECONDS,
    val readTimeoutSeconds: Int = DEFAULT_READ_TIMEOUT_SECONDS,
) {
    companion object {
        const val DEFAULT_MAX_REDIRECTS = 5
        const val MAX_REDIRECTS_UPPER_BOUND = 10
        const val DEFAULT_MAX_RESPONSE_BYTES: Long = 5L * 1024 * 1024
        const val MIN_MAX_RESPONSE_BYTES: Long = 1024
        const val MAX_RESPONSE_BYTES_UPPER_BOUND: Long = 50L * 1024 * 1024
        const val DEFAULT_TIMEOUT_SECONDS = 30
        const val TIMEOUT_UPPER_BOUND_SECONDS = 300
        const val DEFAULT_CONNECT_TIMEOUT_SECONDS = 10
        const val DEFAULT_READ_TIMEOUT_SECONDS = 15
        const val STEP_TIMEOUT_UPPER_BOUND_SECONDS = 120
    }
}
