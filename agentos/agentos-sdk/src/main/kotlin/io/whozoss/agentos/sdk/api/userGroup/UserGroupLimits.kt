package io.whozoss.agentos.sdk.api.userGroup

/** Size bounds of the user-group create and update requests; the server rejects a request beyond them with 400. */
object UserGroupLimits {
    const val MAX_IDS_PER_REQUEST_SET = 200
    const val MAX_NAME_LENGTH = 250
}
