package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/**
 * Live events of the cases, keyed by case id.
 *
 * The bus decouples the readers of a case from its [io.whozoss.agentos.caseFlow.CaseRuntime]: a reader subscribes
 * to a case id whether or not a runtime exists, and receives the events of a runtime created later. It is
 * process-local and an interface, so that a distributed implementation can replace the in-memory one.
 */
interface CaseEventBus {
    /** Non-blocking. Returns false when the live buffer of that case rejected the event (counted as a delivery failure). */
    fun publish(event: CaseEvent): Boolean

    /** Hot, no replay. A subscription registered before a publish receives it, whether a runtime existed at subscription time or not. */
    fun subscribe(caseId: UUID): SharedFlow<CaseEvent>

    /** Live number of collectors on [caseId], 0 when nobody listens. Drives eviction. */
    fun subscriberCount(caseId: UUID): StateFlow<Int>

    /** Monotonic count of rejected publishes on [caseId] (replaces the per-runtime counter). */
    fun deliveryFailureCount(caseId: UUID): StateFlow<Long>

    /** Drops the state of [caseId] if nobody subscribes to it. Called on eviction and on terminal status. */
    fun release(caseId: UUID)
}
