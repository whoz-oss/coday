package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import java.time.Instant
import java.util.UUID

/** One notification addressed to one user: the canonical record behind the inbox and the idempotency of producers. */
data class Notification(
    val id: UUID,
    val recipientUserId: UUID,
    val typeId: NotificationTypeId,
    val entity: NotificationEntityReference?,
    val variables: JsonNode,
    val languageTag: String?,
    val createdAt: Instant,
    val expiresAt: Instant,
    val readAt: Instant?,
    val idempotencyKey: String,
    /** Set when the action the notification asked for was done (a question answered, an action approved). */
    val resolvedAt: Instant? = null,
    /** Set when the recipient deleted it from their inbox. The record is kept until it expires, for idempotency. */
    val deletedAt: Instant? = null,
)

/**
 * Outcome of one channel for one notification. The first three are the results of the SDK contract; [SUPPRESSED] is
 * the service's own: the channel was not attempted, because an administrator turned the type off, the user turned the
 * channel off or it is not available.
 *
 * A channel that is eligible but not attempted yet is stored as [RETRYABLE_FAILURE] with zero attempts, so that no
 * extra state exists for a window that lasts one call.
 */
enum class NotificationDeliveryState {
    ACCEPTED,
    RETRYABLE_FAILURE,
    PERMANENT_FAILURE,
    SUPPRESSED,
}

data class NotificationDelivery(
    val id: UUID,
    val notificationId: UUID,
    val channelId: NotificationChannelId,
    val state: NotificationDeliveryState,
    val attempts: Int,
    /** Safe to expose: never an exception message. */
    val reasonCode: String?,
    val providerReference: String?,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** An explicit choice of a user for one type on one channel. Absence means "inherit". */
data class NotificationPreference(
    val userId: UUID,
    val typeId: NotificationTypeId,
    val channelId: NotificationChannelId,
    val enabled: Boolean,
)

/** What [NotificationRecorder.record] stored (or found, for a duplicate). */
data class RecordedNotification(
    val notification: Notification,
    val deliveries: List<NotificationDelivery>,
    val duplicate: Boolean,
)

/** Safe reason codes written on suppressed or failed deliveries. */
object NotificationReasonCodes {
    const val USER_DISABLED = "USER_DISABLED"
    const val CHANNEL_UNAVAILABLE = "CHANNEL_UNAVAILABLE"
    const val TYPE_DISABLED = "TYPE_DISABLED"
    const val EXCEPTION = "EXCEPTION"
}
