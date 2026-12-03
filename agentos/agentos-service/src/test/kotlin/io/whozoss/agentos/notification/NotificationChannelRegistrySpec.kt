package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.notification.channel.InAppNotificationChannel
import io.whozoss.agentos.notification.channel.NotificationChannelRegistry
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailability
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailabilityStatus
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelDescriptor
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryRequest
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryResult
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryStatus
import org.pf4j.PluginManager

private open class TestChannel(
    id: String,
    private val status: NotificationChannelAvailabilityStatus = NotificationChannelAvailabilityStatus.AVAILABLE,
) : NotificationChannel {
    override val descriptor = NotificationChannelDescriptor(NotificationChannelId(id), id, "d")

    override fun availability(configuration: JsonNode?) = NotificationChannelAvailability(status)

    override fun send(
        request: NotificationDeliveryRequest,
        configuration: JsonNode?,
    ) = NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED)
}

private class FirstChannel(
    id: String,
    status: NotificationChannelAvailabilityStatus = NotificationChannelAvailabilityStatus.AVAILABLE,
) : TestChannel(id, status)

private class SecondChannel(
    id: String,
) : TestChannel(id)

class NotificationChannelRegistrySpec :
    StringSpec({
        fun channel(
            id: String,
            status: NotificationChannelAvailabilityStatus = NotificationChannelAvailabilityStatus.AVAILABLE,
        ): NotificationChannel = FirstChannel(id, status)

        /** A channel of another class: the registry counts a channel class once, whatever the number of instances. */
        fun otherChannel(id: String): NotificationChannel = SecondChannel(id)

        fun registry(
            spring: List<NotificationChannel>,
            plugins: List<NotificationChannel> = emptyList(),
        ): NotificationChannelRegistry {
            val pluginManager = mockk<PluginManager>()
            every { pluginManager.getExtensions(NotificationChannel::class.java) } returns plugins
            return NotificationChannelRegistry(spring, pluginManager)
        }

        "merges the Spring channels and the plugin extensions" {
            val registry = registry(listOf(InAppNotificationChannel()), listOf(channel("plugin-channel")))

            registry.initialize()

            registry.all().map { it.descriptor.id.value } shouldContainExactly listOf("in-app", "plugin-channel")
            registry.find(NotificationIds.IN_APP)?.descriptor?.title shouldBe "In the app"
            registry.find(NotificationChannelId("nope")) shouldBe null
        }

        "a duplicate channel id fails the startup, naming the id" {
            val registry = registry(listOf(channel("same"), otherChannel("same")))

            shouldThrow<IllegalStateException> { registry.initialize() }.message shouldContain "same"
        }

        "a channel whose configuration schema is not supported fails the startup, naming the channel and the property" {
            val nested =
                object : NotificationChannel {
                    override val descriptor =
                        NotificationChannelDescriptor(
                            NotificationChannelId("nested"),
                            "n",
                            "d",
                            ObjectMapper().readTree(
                                """{"type":"object","properties":{"server":{"type":"object"}}}""",
                            ),
                        )

                    override fun availability(configuration: JsonNode?) =
                        NotificationChannelAvailability(NotificationChannelAvailabilityStatus.AVAILABLE)

                    override fun send(
                        request: NotificationDeliveryRequest,
                        configuration: JsonNode?,
                    ) = NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED)
                }

            val message = shouldThrow<IllegalStateException> { registry(listOf(nested)).initialize() }.message

            message shouldContain "nested"
            message shouldContain "server"
        }
    })
