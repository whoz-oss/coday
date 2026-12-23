package io.whozoss.agentos.sdk.auth

import io.whozoss.agentos.sdk.credential.Credential

/** A per-call grant for a server-pinned HTTP environment, not a reusable business credential.
 * Kept compatible with the existing ToolContext constructor and credential supplier ABI.
 */
interface EnvironmentAccess : () -> Credential? {
    val gatewayBaseUrl: String
}
