package io.whozoss.agentos.notification.channel

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailability
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailabilityStatus
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelDescriptor
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryRequest
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryResult
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryStatus
import org.springframework.stereotype.Component

/**
 * The persisted inbox, titled "In-app". The inbox record, written before any channel is called, is the delivery: there
 * is nothing left to do here, so [send] accepts. The description says that it always reaches the inbox and may also be
 * shown in the Companion and as a device alert.
 */
@Component
class InAppNotificationChannel : NotificationChannel {
    override val descriptor =
        NotificationChannelDescriptor(
            id = NotificationIds.IN_APP,
            title = "In-app",
            description = "Always delivered to the inbox. It may also be shown in the Companion and as a device alert.",
        )

    override fun availability(configuration: JsonNode?) =
        NotificationChannelAvailability(NotificationChannelAvailabilityStatus.AVAILABLE)

    override fun send(
        request: NotificationDeliveryRequest,
        configuration: JsonNode?,
    ) = NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED)
}
