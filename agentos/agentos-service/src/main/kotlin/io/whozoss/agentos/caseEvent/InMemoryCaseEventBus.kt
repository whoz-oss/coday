package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-local [CaseEventBus]: one hot [MutableSharedFlow] per case id, created on the first subscribe, count
 * lookup or publish.
 *
 * The flow keeps the settings the runtime emitter always had: no replay, a buffer of [BUFFER_CAPACITY] for slow
 * collectors and a non-blocking `tryEmit`. There is deliberately no `DROP_OLDEST`: a full buffer makes the rejection
 * observable (see [deliveryFailureCount]) instead of discarding an event silently.
 *
 * ## No orphan subscriber
 * Every access goes through [ConcurrentHashMap.computeIfAbsent], and [release] removes an entry only inside
 * [ConcurrentHashMap.compute], atomically with `subscriptionCount == 0`. A collector that is registered on a flow
 * therefore always keeps that flow in the map, and later publishes reach it.
 *
 * Known window: a [SharedFlow] registers a collector when collection starts, not when [subscribe] returns. A reader
 * must start collecting right after subscribing (undispatched), as the SSE controller does; a release in between
 * would hand the next publisher a fresh flow.
 */
@Component
class InMemoryCaseEventBus : CaseEventBus {
    private class Channel {
        private val mutableEvents =
            MutableSharedFlow<CaseEvent>(
                replay = 0, // No replay: reconnection is handled by the history read.
                extraBufferCapacity = BUFFER_CAPACITY,
            )
        private val mutableFailures = MutableStateFlow(0L)

        val events: SharedFlow<CaseEvent> = mutableEvents.asSharedFlow()
        val failures: StateFlow<Long> = mutableFailures.asStateFlow()
        val subscribers: StateFlow<Int> get() = mutableEvents.subscriptionCount

        fun publish(event: CaseEvent): Boolean {
            val accepted = mutableEvents.tryEmit(event)
            if (!accepted) mutableFailures.update { it + 1 }
            return accepted
        }
    }

    private val channels = ConcurrentHashMap<UUID, Channel>()

    private fun channel(caseId: UUID): Channel = channels.computeIfAbsent(caseId) { Channel() }

    override fun publish(event: CaseEvent): Boolean = channel(event.caseId).publish(event)

    override fun subscribe(caseId: UUID): SharedFlow<CaseEvent> = channel(caseId).events

    override fun subscriberCount(caseId: UUID): StateFlow<Int> = channel(caseId).subscribers

    override fun deliveryFailureCount(caseId: UUID): StateFlow<Long> = channel(caseId).failures

    override fun release(caseId: UUID) {
        channels.computeIfPresent(caseId) { _, channel -> channel.takeIf { it.subscribers.value > 0 } }
    }

    companion object {
        /** Buffer for slow consumers, on top of the collectors' own. */
        const val BUFFER_CAPACITY = 100
    }
}
