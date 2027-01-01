package io.whozoss.agentos.plugins.http.web

import io.whozoss.agentos.plugins.http.LastFailureRegistry
import io.whozoss.agentos.plugins.http.net.OutboundUrlPolicy
import okhttp3.OkHttpClient

/**
 * What every [WebFetchToolProvider] of the plugin shares: the client (policy DNS, no redirect, no idle connection kept),
 * the outbound URL policy built from the platform settings, those settings, and the failure registry.
 */
class WebFetchServices(
    val client: OkHttpClient,
    val policy: OutboundUrlPolicy,
    val platform: WebFetchPlatformSettings,
    val failures: LastFailureRegistry = LastFailureRegistry(),
)
