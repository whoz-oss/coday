package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.notification.admin.NotificationChannelSetting
import io.whozoss.agentos.notification.admin.NotificationInstancePolicy
import io.whozoss.agentos.notification.admin.NotificationTypeSetting
import io.whozoss.agentos.notification.channel.NotificationChannelRegistry
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailability
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailabilityStatus
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelDescriptor
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryRequest
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryResult
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryStatus
import org.pf4j.PluginManager
import java.time.Instant

class NotificationInstancePolicySpec :
    StringSpec({
        val mapper = ObjectMapper()
        val now = Instant.parse("2026-12-01T10:00:00Z")
        val requiredHost =
            mapper.readTree("""{"type":"object","required":["host"],"properties":{"host":{"type":"string"}}}""")

        class FakeChannel(
            id: String,
            schema: JsonNode? = null,
            private val check: (JsonNode?) -> NotificationChannelAvailability = {
                NotificationChannelAvailability(NotificationChannelAvailabilityStatus.AVAILABLE)
            },
        ) : NotificationChannel {
            var checkedWith: JsonNode? = null
            var checks = 0
            override val descriptor = NotificationChannelDescriptor(NotificationChannelId(id), id, "d", schema)

            override fun availability(configuration: JsonNode?): NotificationChannelAvailability {
                checks++
                checkedWith = configuration
                return check(configuration)
            }

            override fun send(
                request: NotificationDeliveryRequest,
                configuration: JsonNode?,
            ) = NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED)
        }

        class Fixture(
            vararg channels: NotificationChannel,
        ) {
            val settings = InMemoryNotificationSettingRepository()
            val policy: NotificationInstancePolicy

            init {
                val pluginManager = mockk<PluginManager>()
                every { pluginManager.getExtensions(NotificationChannel::class.java) } returns emptyList()
                policy = NotificationInstancePolicy(NotificationChannelRegistry(channels.toList(), pluginManager), settings)
            }

            fun channelSetting(
                id: String,
                enabled: Boolean = true,
                json: String = "{}",
            ) = settings.saveChannelSetting(
                NotificationChannelSetting(
                    NotificationChannelId(id),
                    enabled,
                    mapper.readTree(json) as com.fasterxml.jackson.databind.node.ObjectNode,
                    now,
                    "admin",
                ),
            )
        }

        "with no setting every registered channel and every type is enabled" {
            val f = Fixture(FakeChannel("ok"))
            val snapshot = f.policy.snapshot()

            snapshot.isChannelAvailable(NotificationChannelId("ok")) shouldBe true
            snapshot.isTypeEnabled(NotificationTypeId("anything")) shouldBe true
            snapshot.instanceDefault(NotificationTypeId("anything"), NotificationChannelId("ok")) shouldBe null
            snapshot.configuration(NotificationChannelId("ok")) shouldBe null
        }

        "availableChannels keeps only the channels reporting AVAILABLE, in registry order" {
            val f =
                Fixture(
                    FakeChannel("a"),
                    FakeChannel("off") { NotificationChannelAvailability(NotificationChannelAvailabilityStatus.DISABLED) },
                    FakeChannel("unset") { NotificationChannelAvailability(NotificationChannelAvailabilityStatus.NOT_CONFIGURED) },
                    FakeChannel("b"),
                )

            f.policy.snapshot().availableChannels().map { it.descriptor.id.value } shouldContainExactly listOf("a", "b")
        }

        "a channel an administrator disabled is DISABLED, and its availability is not asked" {
            val channel = FakeChannel("c")
            val f = Fixture(channel)
            f.channelSetting("c", enabled = false)

            val status = f.policy.snapshot().channelStatus(NotificationChannelId("c"))

            status.status shouldBe NotificationChannelAvailabilityStatus.DISABLED
            channel.checks shouldBe 0
        }

        "a missing required field is NOT_CONFIGURED, and the channel is not asked" {
            val channel = FakeChannel("c", requiredHost)
            val f = Fixture(channel)

            f.policy.snapshot().channelStatus(NotificationChannelId("c")).status shouldBe
                NotificationChannelAvailabilityStatus.NOT_CONFIGURED
            channel.checks shouldBe 0
        }

        "the stored configuration is what the availability check receives" {
            val channel = FakeChannel("c", requiredHost)
            val f = Fixture(channel)
            f.channelSetting("c", json = """{"host":"smtp"}""")

            f.policy.snapshot().channelStatus(NotificationChannelId("c")).status shouldBe
                NotificationChannelAvailabilityStatus.AVAILABLE
            channel.checkedWith shouldBe mapper.readTree("""{"host":"smtp"}""")
        }

        "a channel reporting NOT_CONFIGURED or INVALID_CONFIGURATION keeps that status and is unavailable" {
            val f =
                Fixture(
                    FakeChannel("unset") { NotificationChannelAvailability(NotificationChannelAvailabilityStatus.NOT_CONFIGURED) },
                    FakeChannel("bad") { NotificationChannelAvailability(NotificationChannelAvailabilityStatus.INVALID_CONFIGURATION, "BAD") },
                )
            val snapshot = f.policy.snapshot()

            snapshot.channelStatus(NotificationChannelId("unset")).status shouldBe NotificationChannelAvailabilityStatus.NOT_CONFIGURED
            snapshot.channelStatus(NotificationChannelId("bad")).reasonCode shouldBe "BAD"
            snapshot.isChannelAvailable(NotificationChannelId("bad")) shouldBe false
        }

        "a channel whose availability check throws is INVALID_CONFIGURATION and unavailable" {
            val f = Fixture(FakeChannel("broken") { error("password is hunter2") }, FakeChannel("fine"))
            val snapshot = f.policy.snapshot()

            snapshot.channelStatus(NotificationChannelId("broken")).status shouldBe
                NotificationChannelAvailabilityStatus.INVALID_CONFIGURATION
            snapshot.channelStatus(NotificationChannelId("broken")).reasonCode shouldBe "EXCEPTION"
            snapshot.availableChannels().map { it.descriptor.id.value } shouldContainExactly listOf("fine")
        }

        "an unregistered channel is DISABLED and never available" {
            val f = Fixture(FakeChannel("ok"))

            f.policy.snapshot().isChannelAvailable(NotificationChannelId("ghost")) shouldBe false
        }

        "types and instance defaults are read from the settings, and settings of unknown ids are ignored" {
            val f = Fixture(FakeChannel("in-app"))
            f.settings.saveTypeSetting(
                NotificationTypeSetting(
                    NotificationTypeId("t"),
                    false,
                    mapOf(NotificationChannelId("in-app") to false),
                    now,
                    "admin",
                ),
            )
            f.channelSetting("gone-plugin", enabled = false)
            val snapshot = f.policy.snapshot()

            snapshot.isTypeEnabled(NotificationTypeId("t")) shouldBe false
            snapshot.instanceDefault(NotificationTypeId("t"), NotificationChannelId("in-app")) shouldBe false
            snapshot.availableChannels().map { it.descriptor.id.value } shouldContainExactly listOf("in-app")
        }

        "every snapshot reads the settings again: there is no cache" {
            val f = Fixture(FakeChannel("c"))
            f.policy.snapshot().isChannelAvailable(NotificationChannelId("c")) shouldBe true

            f.channelSetting("c", enabled = false)

            f.policy.snapshot().isChannelAvailable(NotificationChannelId("c")) shouldBe false
        }
    })
