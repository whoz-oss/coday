package io.whozoss.agentos.sdk.notification

import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/** Stable identifier contributed by a notification catalog provider. */
@JvmInline
value class NotificationTypeId(
    val value: String,
)

/** Stable identifier for an optional catalog category. */
@JvmInline
value class NotificationCategoryId(
    val value: String,
)

/** Stable identifier for a channel contributed by the service or a plugin. */
@JvmInline
value class NotificationChannelId(
    val value: String,
)

/** A generic link target. Authorization for the referenced entity is checked on read. */
data class NotificationEntityReference(
    val type: String,
    val id: UUID,
)

/**
 * Business event submitted by a producer. One event addresses one existing AgentOS user.
 * [variables] contains semantic, non-rendered values for the registered type. The producer
 * does not choose a channel or read preferences.
 *
 * [idempotencyKey] must remain stable when the producer retries the same source event for this
 * recipient. It must not contain a secret or user-facing message text.
 */
data class NotificationEvent(
    val typeId: NotificationTypeId,
    val recipientUserId: UUID,
    val entity: NotificationEntityReference? = null,
    val variables: JsonNode,
    val languageTag: String? = null,
    val occurredAt: Instant,
    val idempotencyKey: String,
)

/** Result of recording a producer event; duplicate submissions return the original notification ID. */
data class NotificationPublishReceipt(
    val notificationId: UUID,
    val duplicate: Boolean,
)

/** Producer-facing boundary. Implementations resolve catalog and channel policy internally. */
fun interface NotificationEventPublisher {
    fun publish(event: NotificationEvent): NotificationPublishReceipt
}
