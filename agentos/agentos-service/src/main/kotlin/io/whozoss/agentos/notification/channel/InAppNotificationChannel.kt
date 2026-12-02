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
 * The persisted inbox. The inbox record, written before any channel is called, is the delivery: there is nothing
 * left to do here, so [send] accepts.
 */
@Component
class InAppNotificationChannel : NotificationChannel {
    override val descriptor =
        NotificationChannelDescriptor(
            id = NotificationIds.IN_APP,
            title = "In the app",
            description = "Shown in the notification bell.",
        )

    override fun availability(configuration: JsonNode?) =
        NotificationChannelAvailability(NotificationChannelAvailabilityStatus.AVAILABLE)

    override fun send(
        request: NotificationDeliveryRequest,
        configuration: JsonNode?,
    ) = NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED)
}
