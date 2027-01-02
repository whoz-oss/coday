package io.whozoss.agentos.plugins.http.web

import io.whozoss.agentos.plugins.http.net.HttpClientHolder
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import mu.KLogging

/**
 * Singleton holder for the [WebFetchServices], living in the plugin classloader: created when the plugin starts,
 * released when it stops. The `WEB_FETCH` integrations have a client of their own: their policy is never relaxed by
 * the switch of the `HTTP_API` integrations, only by the explicit `agentos.web-fetch.*` settings.
 */
object WebFetchPluginHolder : KLogging() {

    private class Started(val clientHolder: HttpClientHolder, val services: WebFetchServices)

    @Volatile
    private var started: Started? = null

    val services: WebFetchServices
        get() = checkNotNull(started?.services) { "WEB_FETCH is not started" }

    fun start(settings: WebFetchPlatformSettings = WebFetchPlatformSettings.load()) {
        val policy = OutboundUrlPolicy(
            allowPlainHttp = settings.allowPlainHttp,
            allowPrivateAddresses = settings.allowPrivateAddresses,
        )
        logger.info {
            "WEB_FETCH outbound policy: ${if (settings.allowPlainHttp) "plain HTTP allowed" else "https only"}, " +
                "${if (settings.allowPrivateAddresses) "private and local addresses ALLOWED" else "public addresses only"}, " +
                "platform domain list ${if (settings.allowedDomains.isRestricting) "set" else "not set"}"
        }
        // No idle connection is kept: every request, each redirect hop included, resolves its host through the policy DNS.
        val clientHolder = HttpClientHolder(policy, reuseConnections = false)
        started = Started(clientHolder, WebFetchServices(client = clientHolder.client, policy = policy, platform = settings))
    }

    fun shutdown() {
        started?.clientHolder?.shutdown()
        started = null
    }
}
