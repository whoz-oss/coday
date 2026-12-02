package io.whozoss.agentos.lumisdata

/**
 * The URL space of the Lumisdata bridge, shared by [LumisdataController] and
 * [io.whozoss.agentos.security.declarative.AgentOsAuthenticationFilter], which must not drift apart: the filter
 * skips identity resolution for every request below [BASE_PATH].
 *
 * Not conditional on the feature flag on purpose: the exemption of the filter holds whether the bridge is enabled or
 * not, so that a request to a disabled endpoint never resolves, nor creates, a user either.
 */
object LumisdataPaths {
    /** Everything the bridge may call lives below this prefix. */
    const val BASE_PATH = "/api/integrations/lumisdata"

    /** The one URL the bridge posts every chat event to. */
    const val EVENTS_PATH = "$BASE_PATH/events"

    /** Prefix test used by the authentication filter: the trailing slash keeps a sibling path from matching. */
    const val BASE_PATH_PREFIX = "$BASE_PATH/"
}
