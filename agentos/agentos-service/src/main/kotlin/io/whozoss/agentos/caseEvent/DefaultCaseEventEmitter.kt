package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.orchestration.CaseEventEmitter
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import mu.KLogging
import java.util.UUID

/**
 * The emitter of one case's runtime: a thin view of [bus] on [caseId].
 * Provides hot observable event emission with buffering, held by the bus so that readers of the case
 * do not depend on this runtime. Does NOT handle storage - that's the responsibility of a separate persistence layer.
 */
class DefaultCaseEventEmitter(
    private val caseId: UUID,
    private val bus: CaseEventBus,
) : CaseEventEmitter {
    override val events: SharedFlow<CaseEvent> get() = bus.subscribe(caseId)

    /** Monotonic signal that a non-blocking emission could not be delivered. */
    val deliveryFailureCount: StateFlow<Long> get() = bus.deliveryFailureCount(caseId)

    /**
     * Current number of active collectors on this case.
     * Exposed as a [StateFlow] so callers can suspend until at least N subscribers
     * are registered — useful for tests that need a deterministic subscription barrier
     * before emitting on a hot flow with replay=0.
     */
    val subscriptionCount: StateFlow<Int> get() = bus.subscriberCount(caseId)

    /**
     * Emit an event to all collectors.
     * Non-blocking - the bus uses tryEmit to avoid suspending the case thread.
     */
    override fun emit(event: CaseEvent) {
        logger.debug { "[Case ${event.caseId}] Emitting event: ${event::class.simpleName}" }
        if (!bus.publish(event)) {
            logger.warn { "[Case ${event.caseId}] Event could not enter the live buffer: ${event::class.simpleName}" }
        }
    }

    companion object : KLogging()
}
