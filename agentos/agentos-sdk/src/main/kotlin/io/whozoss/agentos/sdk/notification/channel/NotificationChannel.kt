package io.whozoss.agentos.sdk.notification.channel

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import org.pf4j.ExtensionPoint
import java.time.Instant
import java.util.UUID

/** Public metadata used by the catalog and to generate an admin configuration form. */
data class NotificationChannelDescriptor(
    val id: NotificationChannelId,
    val title: String,
    val description: String,
    /** JSON Schema for configuration fields; secret properties must be marked `writeOnly`. */
    val configurationSchema: JsonNode? = null,
)

enum class NotificationChannelAvailabilityStatus {
    AVAILABLE,
    DISABLED,
    NOT_CONFIGURED,
    INVALID_CONFIGURATION,
}

/** Safe status for APIs and logs; it never contains configuration values. */
data class NotificationChannelAvailability(
    val status: NotificationChannelAvailabilityStatus,
    val reasonCode: String? = null,
)

/** Channel-neutral data passed to one channel adapter after policy resolution. */
data class NotificationDeliveryRequest(
    val notificationId: UUID,
    val deliveryId: UUID,
    val recipientUserId: UUID,
    val typeId: NotificationTypeId,
    val entity: NotificationEntityReference?,
    val variables: JsonNode,
    val languageTag: String?,
    val createdAt: Instant,
    val idempotencyKey: String,
)

enum class NotificationDeliveryStatus {
    ACCEPTED,
    RETRYABLE_FAILURE,
    PERMANENT_FAILURE,
}

/** Result for one channel attempt. [reasonCode] must be safe to expose and must not contain secrets. */
data class NotificationDeliveryResult(
    val status: NotificationDeliveryStatus,
    val providerReference: String? = null,
    val reasonCode: String? = null,
)

/**
 * PF4J channel contract. Runtime configuration may contain secrets and is never an API response;
 * adapters must not log it. The admin-facing [descriptor] contains schema only, never values.
 */
interface NotificationChannel : ExtensionPoint {
    val descriptor: NotificationChannelDescriptor

    fun availability(configuration: JsonNode?): NotificationChannelAvailability

    fun send(
        request: NotificationDeliveryRequest,
        configuration: JsonNode?,
    ): NotificationDeliveryResult
}
