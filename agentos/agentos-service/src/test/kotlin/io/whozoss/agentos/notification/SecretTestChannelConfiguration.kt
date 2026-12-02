package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailability
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailabilityStatus
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelDescriptor
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryRequest
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryResult
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryStatus
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

/**
 * Registers a channel with a configuration schema holding a secret, as a plugin would: `host` and `token` are
 * required, `token` is `writeOnly`. No type of the catalog uses it, so it only shows in the administration view.
 */
@TestConfiguration
class SecretTestChannelConfiguration {
    @Bean
    fun secretTestChannel(): NotificationChannel = SecretTestChannel()

    companion object {
        val ID = NotificationChannelId("secret-test")
    }
}

class SecretTestChannel : NotificationChannel {
    override val descriptor =
        NotificationChannelDescriptor(
            id = SecretTestChannelConfiguration.ID,
            title = "Secret test",
            description = "A channel with a secret.",
            configurationSchema =
                ObjectMapper().readTree(
                    """
                    {"type":"object","required":["host","token"],"properties":{
                      "host":{"type":"string","title":"Host","maxLength":50},
                      "port":{"type":"integer","title":"Port"},
                      "token":{"type":"string","title":"Token","writeOnly":true}
                    }}
                    """,
                ),
        )

    override fun availability(configuration: JsonNode?) =
        NotificationChannelAvailability(NotificationChannelAvailabilityStatus.AVAILABLE)

    override fun send(
        request: NotificationDeliveryRequest,
        configuration: JsonNode?,
    ) = NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED)
}
