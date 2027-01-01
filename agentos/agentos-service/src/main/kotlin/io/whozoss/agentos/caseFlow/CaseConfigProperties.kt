package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.sdk.api.namespace.AdminCaseListing
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Runtime configuration for the case execution engine.
 *
 * Bound from the `agentos.case` prefix in application.yml.
 *
 * Override with environment variables (Spring Boot relaxed binding):
 * - AGENTOS_CASE_IDLE_EVICTION_GRACE_MS
 * - AGENTOS_CASE_SSE_HEARTBEAT_INTERVAL_MS
 * - AGENTOS_CASE_GLOBAL_EVENTS_POLL_INTERVAL_MS
 * - AGENTOS_CASE_SUMMARY_ENABLED
 * - AGENTOS_CASE_ADMIN_CASE_LISTING_DEFAULT
 * - AGENTOS_CASE_ROOM_OBSERVER_ENABLED
 * - AGENTOS_CASE_ROOM_OBSERVER_DEBOUNCE_MS
 * - AGENTOS_CASE_ROOM_OBSERVER_DISMISS_COOLDOWN_MESSAGES
 * - AGENTOS_CASE_CLIENT_SESSION_CONTEXT_KEYS
 *
 * Example (application.yml):
 * ```yaml
 * agentos:
 *   case:
 *     idle-eviction-grace-ms: 300000        # 5 min (default)
 *     sse-heartbeat-interval-ms: 30000      # 30 s (default)
 *     global-events-poll-interval-ms: 5000  # 5 s (default)
 *     summary-enabled: true            # case summaries feeding the case search (default)
 *     admin-case-listing-default: OWN       # OWN, SWITCH or ALL (default OWN)
 *     room-observer-enabled: true           # invited agents watch the case and raise their hand (default)
 *     room-observer-debounce-ms: 3500       # quiet time after a human message before the observer reads (default)
 *     room-observer-dismiss-cooldown-messages: 3  # messages after a Dismiss before that agent can raise again (default)
 * ```
 */
@ConfigurationProperties(prefix = "agentos.case")
data class CaseConfigProperties(
    /**
     * Grace period after the last SSE subscriber disconnects from an idle case before
     * the runtime is evicted from memory.
     *
     * Aligned with typical LLM prompt-cache TTLs (~5 min): keeping the runtime alive
     * beyond that offers no cache benefit. A user who takes more than 5 min to reply
     * is unlikely to continue the conversation immediately.
     *
     * Defaults to 5 min (300 000 ms).
     */
    val idleEvictionGraceMs: Long = 5 * 60 * 1_000L,

    /**
     * Interval between SSE keep-alive comment frames sent to connected clients.
     *
     * When a case is IDLE the live flow emits nothing. Tomcat cannot detect a client
     * disconnect until the next write attempt. Without periodic writes, the collector
     * coroutine stays suspended indefinitely, keeping the SharedFlow subscriber alive
     * and preventing the eviction watcher from seeing `subscriptionCount == 0`.
     *
     * A comment frame is invisible to the browser EventSource API but forces a socket
     * write that reveals the disconnect on the next heartbeat after the client closes.
     *
     * Defaults to 30 s (30 000 ms).
     */
    val sseHeartbeatIntervalMs: Long = 30_000L,

    /**
     * Interval between re-scans of the active-case set for the global "my events" SSE
     * stream (`GET /api/cases/events/mine`).
     *
     * There is no push-based case-created/case-removed event to react to, so the global
     * stream polls [CaseService.getAllLiveViews] intersected with
     * [CaseService.findConcerningUser] on this cadence to start/stop per-case collectors.
     *
     * Defaults to 5 s (5 000 ms).
     */
    val globalEventsPollIntervalMs: Long = 5_000L,

    /**
     * Whether a short summary is generated and kept up to date for each top-level case (it feeds the
     * case search). Each refresh is one small utility LLM call on the namespace default model, see
     * [CaseSummaryService]. Set to false to switch the feature off; existing summaries are kept.
     *
     * Defaults to true.
     */
    val summaryEnabled: Boolean = true,

    /**
     * Platform default of the namespace setting [io.whozoss.agentos.namespace.Namespace.adminCaseListing]:
     * which cases the administrators of a namespace see in their case list. [AdminCaseListing.OWN] their own,
     * [AdminCaseListing.SWITCH] their own with a switch to all, [AdminCaseListing.ALL] all.
     * A namespace that sets the option itself keeps its own value; `null` there inherits this one.
     *
     * It only drives the list the UI shows. It does not change who may read which case, nor the behaviour of
     * `GET /api/cases/by-parentId/{parentId}`, whose namespace-ADMIN listing is always unfiltered.
     *
     * Defaults to [AdminCaseListing.OWN].
     */
    val adminCaseListingDefault: AdminCaseListing = AdminCaseListing.OWN,

    /**
     * Whether the agents invited into a case ([Case.invitedAgentNames]) watch its discussion and raise their hand
     * ([CaseRoomObserverService]). Each evaluation is one small utility LLM call on the namespace default model.
     * Set to false to switch the feature off: invited agents stay listed, and no hand is raised.
     *
     * Defaults to true.
     */
    val roomObserverEnabled: Boolean = true,

    /**
     * Quiet time, after a human message of a case, before its observer reads the discussion. A new human message
     * during that time restarts it, so that a burst of messages costs one evaluation, not one per message.
     *
     * Defaults to 3.5 s (3 500 ms).
     */
    val roomObserverDebounceMs: Long = 3_500L,

    /**
     * Messages of the discussion (messages, questions, answers) that must follow a dismissed hand before its agent
     * can raise a new one. The observer is told about the dismissed points, but a model rewords them freely, so the
     * text of a reason cannot tell a new point from the same one: this cooldown is what really keeps a dismissed
     * agent quiet for a while. 0 switches it off.
     *
     * Defaults to 3.
     */
    val roomObserverDismissCooldownMessages: Int = 3,

    /**
     * The keys of the session context that a client may post with a message (`POST /api/cases/{id}/messages`). Every
     * other key of what a client sends is dropped, so that a client cannot write what the agents read as coming from
     * the server. The identity of the sender (`userContext`, `preferredLanguage`) is never posted: the server builds it
     * from its own records, and the keys the server writes itself cannot be listed here, or the startup stops (see
     * [SessionContextKeys.RESERVED_FOR_SERVER]). The context the scheduler, the chat bridge and the case starter
     * build is not affected: it does not come from a client.
     *
     * Comma-separated in `AGENTOS_CASE_CLIENT_SESSION_CONTEXT_KEYS`. Defaults to `flowConfiguration`, the recipe of a
     * LOOP agent that the launch page sends. An empty value accepts no key at all.
     */
    val clientSessionContextKeys: List<String> = SessionContextKeys.DEFAULT_CLIENT_KEYS,
) {
    init {
        val reserved = clientSessionContextKeys.map { it.trim() }.filter { it in SessionContextKeys.RESERVED_FOR_SERVER }
        require(reserved.isEmpty()) {
            "agentos.case.client-session-context-keys cannot list keys the server writes itself: $reserved"
        }
    }
}
