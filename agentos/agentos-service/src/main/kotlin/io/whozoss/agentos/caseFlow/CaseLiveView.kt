package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant
import java.util.UUID

/**
 * Read-only observation handle of a case held in memory.
 *
 * It is what an observer of a live case (SSE controllers, delegation, scheduled prompts) needs: the live event
 * flow, the live status and the signals that tell whether the case is working. It offers no way to drive the
 * execution of the case (run, stop, admission): that stays with the service.
 */
interface CaseLiveView {
    val id: UUID
    val namespaceId: UUID

    /** The case's immutable creation timestamp. */
    val caseCreatedAt: Instant

    /** Hot flow of the events emitted by the case, without replay. */
    val events: SharedFlow<CaseEvent>

    /**
     * Reactive view of the current [CaseStatus], initialised to the persisted status of the case.
     * Can be combined with [subscriptionCount] to react to the conjunction of "case is idle" and
     * "no SSE subscribers".
     */
    val status: StateFlow<CaseStatus>

    /** Number of active collectors of [events]. Useful as a synchronisation barrier in tests. */
    val subscriptionCount: StateFlow<Int>

    /** Monotonic count of non-blocking live emissions rejected by the buffer of [events]. */
    val deliveryFailureCount: StateFlow<Long>

    /**
     * Monotonic count of this case's activity: every event it emits and every recorded activity.
     * Only its changes matter: a delegation waiting on this case compares two readings to tell a
     * sub-case that is working from a silent one.
     */
    val activityCount: Long

    /**
     * True while a tool call of the current agent run has started and not answered yet. A delegation waiting on
     * this case does not count that time against its inactivity budget: the tool's own timeout bounds it
     * (a bash command, an MCP or an HTTP call), and a build or a test run legitimately stays silent for minutes.
     * Agent runs are serial, so whatever is left when a run ends (a cancelled tool, a tool whose cancellation
     * escaped, never answers) is dropped then.
     */
    val isToolRunning: Boolean

    /** True while a turn of the case holds its runtime (claimed and not released yet); same value as the runtime's own check. */
    val isRunning: Boolean

    /**
     * The conversation as it effectively stands: the log without what a re-run of a user message cut off.
     */
    fun effectiveConversation(): List<CaseEvent>
}
