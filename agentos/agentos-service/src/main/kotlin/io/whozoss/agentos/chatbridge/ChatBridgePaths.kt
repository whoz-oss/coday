package io.whozoss.agentos.chatbridge

/**
 * The URL space of the bridge, shared by [ChatBridgeController] and the authentication filter, which skips identity
 * resolution below [BASE_PATH]. Not conditional on the feature flag: a request to a disabled endpoint must not create a
 * user either.
 */
object ChatBridgePaths {
    const val BASE_PATH = "/api/integrations/chat-bridge"

    const val EVENTS_PATH = "$BASE_PATH/events"

    /** The trailing slash keeps a sibling such as `chat-bridge-evil` from matching. */
    const val BASE_PATH_PREFIX = "$BASE_PATH/"
}
