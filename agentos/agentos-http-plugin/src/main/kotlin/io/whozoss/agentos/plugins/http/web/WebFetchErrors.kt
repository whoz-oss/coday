package io.whozoss.agentos.plugins.http.web

/** Stable `errorType` values of the `WEB_FETCH` tool, on top of the ones of [io.whozoss.agentos.plugins.http.HttpApiErrors]. */
object WebFetchErrors {
    const val DOMAIN_NOT_ALLOWED = "DOMAIN_NOT_ALLOWED"
    const val REDIRECT_REFUSED = "REDIRECT_REFUSED"
    const val CONTENT_TYPE_REFUSED = "CONTENT_TYPE_REFUSED"
    const val TIMEOUT = "TIMEOUT"
}
