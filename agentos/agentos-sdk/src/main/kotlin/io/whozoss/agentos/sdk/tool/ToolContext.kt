package io.whozoss.agentos.sdk.tool

import io.whozoss.agentos.sdk.auth.CredentialProvider
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import java.util.UUID

/**
 * Execution context passed to every [StandardTool.execute] call.
 *
 * Carries the identifiers and live event history that a tool may need to:
 * - scope API calls to the correct namespace and user
 * - verify that a read operation was performed before a mutation (anti-hallucination guard)
 * - resolve credentials for authenticated integrations
 *
 * @param namespaceId The namespace in which the current case is running.
 * @param userId The internal AgentOS UUID of the requesting user, or null when the
 *   user could not be resolved (e.g. unauthenticated or service-to-service call).
 * @param userExternalId The identity-provider key of the requesting user (e.g. email
 *   from Cloudflare JWT). Plugins that manage their own auth use this to resolve
 *   the user in their own system without going through AgentOS user management.
 * @param caseEvents A live snapshot of the current case's event list at the moment
 *   of tool invocation. Evaluated lazily — each call reflects events added during
 *   the current agent run, including prior tool responses in the same turn.
 * @param agentName The name of the agent that owns this tool invocation, or null when
 *   the context is not associated with a specific agent (e.g. tool-set resolution at
 *   namespace level). Plugins may use this to exclude the running agent from lists they
 *   build (e.g. the redirect tool excludes the calling agent from eligible targets).
 * @param credentialProvider Pre-scoped credential supplier for the integration this tool
 *   belongs to. Returns the user's stored credential (OAuth tokens, API keys, etc.) or
 *   null if not yet authenticated. Null when no AuthSetting is bound to the integration.
 *   Set together with [authSettingName].
 * @param toolRequestId Identifier of the ToolRequestEvent that caused this invocation, when available.
 * @param authSettingName The name of the Auth Setting bound to the integration this tool belongs to. Set
 *   together with [credentialProvider], null when no provider is bound. Plugins may use it to label the
 *   credential (the BASH plugin names the environment variable carrying the secret after it).
 * @param runCaseId The id of the case the tool runs in, set by the agent runtime, or null outside a live case
 *   (tool-set resolution, a direct invocation through the API). Prefer reading [caseId].
 * @param credentialUserScoped Whether the credential behind [credentialProvider] is the user's **own**: the auth
 *   setting it resolves to is scoped to the user (user-global or user x namespace), not shared by the platform or
 *   the namespace. Decided by the credential layer when the provider is built, never guessed from a tool name.
 *   False when no provider is bound. It lets the platform refuse to let anyone but the user approve the use of
 *   a personal account.
 */
data class ToolContext(
    val namespaceId: UUID,
    val userId: UUID?,
    val userExternalId: String?,
    val caseEvents: List<CaseEvent>,
    val agentName: String? = null,
    val credentialProvider: CredentialProvider? = null,
    val toolRequestId: String? = null,
    val authSettingName: String? = null,
    val runCaseId: UUID? = null,
    val credentialUserScoped: Boolean = false,
) {
    /**
     * The case the tool runs in: [runCaseId] when the runtime set it, otherwise the case of the first of
     * [caseEvents], or null when neither is available (tool-set resolution, a direct invocation through the API).
     *
     * The explicit id comes first because [caseEvents] are filtered per integration and can be empty on the first
     * call of an integration in a case. The events remain a fallback for callers that pass the unfiltered events
     * of the case without setting [runCaseId]. A plugin built against an earlier SDK is unaffected.
     */
    val caseId: UUID? get() = runCaseId ?: caseEvents.firstOrNull()?.caseId
}
