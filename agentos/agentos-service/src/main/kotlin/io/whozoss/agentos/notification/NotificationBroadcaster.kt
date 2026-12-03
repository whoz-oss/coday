package io.whozoss.agentos.notification

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.springframework.stereotype.Component
import java.util.UUID

/** What happened to the notification: it was persisted, or an existing one changed (for example it was resolved). */
enum class NotificationSignalKind {
    CREATED,
    UPDATED,
}

/** A notification was persisted or changed for [userId]: a wake-up hint, the inbox stays the record. */
data class NotificationSignal(
    val userId: UUID,
    val notificationId: UUID,
    val kind: NotificationSignalKind = NotificationSignalKind.CREATED,
)

/**
 * Process-local stream of [NotificationSignal]s, consumed by the global SSE stream of the user. Replays nothing: a
 * client that is not connected fetches its inbox when it connects, so a missed signal loses nothing.
 */
@Component
class NotificationBroadcaster {
    private val signals =
        MutableSharedFlow<NotificationSignal>(
            replay = 0,
            extraBufferCapacity = BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    /** Every signal, whoever it is for: a consumer keeps the ones addressed to its user. */
    fun events(): SharedFlow<NotificationSignal> = signals.asSharedFlow()

    fun publish(signal: NotificationSignal) {
        signals.tryEmit(signal)
    }

    private companion object {
        const val BUFFER_CAPACITY = 64
    }
}
