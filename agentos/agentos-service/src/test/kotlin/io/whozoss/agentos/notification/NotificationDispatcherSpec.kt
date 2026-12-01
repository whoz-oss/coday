package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.notification.catalog.CoreNotificationCatalogProvider
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.notification.channel.InAppNotificationChannel
import io.whozoss.agentos.notification.channel.NotificationChannelRegistry
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCatalogProvider
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailability
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelAvailabilityStatus
import io.whozoss.agentos.sdk.notification.channel.NotificationChannelDescriptor
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryRequest
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryResult
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryStatus
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.pf4j.PluginManager
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class NotificationDispatcherSpec :
    StringSpec({
        val mapper = ObjectMapper()
        val clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC)
        val recipient = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "r", email = "r")
        val caseId = UUID.randomUUID()

        /** An "email" channel registered next to the inbox, behaving as [send] says. */
        class FakeEmail(
            private val availability: NotificationChannelAvailabilityStatus = NotificationChannelAvailabilityStatus.AVAILABLE,
            private val send: () -> NotificationDeliveryResult = { NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED) },
        ) : NotificationChannel {
            var calls = 0
            override val descriptor = NotificationChannelDescriptor(NotificationIds.EMAIL, "E-mail", "d")

            override fun availability(configuration: JsonNode?) = NotificationChannelAvailability(availability)

            override fun send(
                request: NotificationDeliveryRequest,
                configuration: JsonNode?,
            ): NotificationDeliveryResult {
                calls++
                return send()
            }
        }

        class Fixture(
            val email: FakeEmail? = null,
        ) {
            val repository = InMemoryNotificationRepository()
            val preferences = InMemoryNotificationPreferenceRepository()
            val broadcaster = NotificationBroadcaster()
            val signals = mutableListOf<NotificationSignal>()
            val userService = mockk<UserService>()
            private val pluginManager = mockk<PluginManager>()
            val dispatcher: NotificationDispatcher

            init {
                every { userService.findByIds(listOf(recipient.id)) } returns listOf(recipient)
                every { userService.findByIds(match { it != listOf(recipient.id) }) } returns emptyList()
                every { pluginManager.getExtensions(NotificationChannel::class.java) } returns emptyList()
                every { pluginManager.getExtensions(NotificationCatalogProvider::class.java) } returns emptyList()
                val catalog = NotificationCatalogRegistry(listOf(CoreNotificationCatalogProvider()), pluginManager)
                val channels = NotificationChannelRegistry(listOfNotNull(InAppNotificationChannel(), email), pluginManager)
                val recorder =
                    NotificationRecorder(repository, preferences, catalog, channels, NotificationPreferenceResolver(), clock)
                dispatcher = NotificationDispatcher(catalog, userService, recorder, repository, channels, broadcaster, clock)
                // Subscribed before any publication: the flow replays nothing.
                CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster.events().collect { signals += it }
                }
            }

            fun event(
                key: String = "k-${UUID.randomUUID()}",
                typeId: NotificationTypeId = NotificationIds.CASE_ADDED,
                recipientId: UUID = recipient.id,
            ) = NotificationEvent(
                typeId = typeId,
                recipientUserId = recipientId,
                entity = NotificationEntityReference("Case", caseId),
                variables = mapper.createObjectNode().put("caseTitle", "T"),
                occurredAt = clock.instant(),
                idempotencyKey = key,
            )

            fun deliveryOf(
                notificationId: UUID,
                channelId: NotificationChannelId,
            ) = repository.findDeliveries(notificationId).single { it.channelId == channelId }
        }

        "an unknown type is refused, and nothing is recorded" {
            val f = Fixture()

            shouldThrow<IllegalArgumentException> { f.dispatcher.publish(f.event(typeId = NotificationTypeId("ghost"))) }

            f.repository.notifications.isEmpty() shouldBe true
        }

        "an unknown recipient is refused, and nothing is recorded" {
            val f = Fixture()

            shouldThrow<IllegalArgumentException> { f.dispatcher.publish(f.event(recipientId = UUID.randomUUID())) }

            f.repository.notifications.isEmpty() shouldBe true
        }

        "a published event is accepted in the inbox, expires in 30 days, and wakes the recipient up" {
            val f = Fixture()

            val receipt = f.dispatcher.publish(f.event())

            receipt.duplicate shouldBe false
            val stored = f.repository.notifications.getValue(receipt.notificationId)
            stored.expiresAt shouldBe clock.instant().plus(INBOX_RETENTION)
            f.deliveryOf(receipt.notificationId, NotificationIds.IN_APP).state shouldBe NotificationDeliveryState.ACCEPTED
            f.signals shouldBe listOf(NotificationSignal(recipient.id, receipt.notificationId))
        }

        "an e-mail channel that is not registered is suppressed as unavailable, the inbox is unaffected" {
            val f = Fixture()

            val receipt = f.dispatcher.publish(f.event())

            val email = f.deliveryOf(receipt.notificationId, NotificationIds.EMAIL)
            email.state shouldBe NotificationDeliveryState.SUPPRESSED
            email.reasonCode shouldBe NotificationReasonCodes.CHANNEL_UNAVAILABLE
        }

        "a duplicate key returns the original notification, with no new record, no signal and no channel call" {
            val email = FakeEmail()
            val f = Fixture(email)
            val first = f.dispatcher.publish(f.event(key = "same"))
            val callsAfterFirst = email.calls
            f.signals.clear()

            val second = f.dispatcher.publish(f.event(key = "same"))

            second.duplicate shouldBe true
            second.notificationId shouldBe first.notificationId
            f.repository.notifications.size shouldBe 1
            f.signals.isEmpty() shouldBe true
            email.calls shouldBe callsAfterFirst
        }

        "the same key for two recipients is not a duplicate" {
            val f = Fixture()
            val other = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "o", email = "o")
            every { f.userService.findByIds(listOf(other.id)) } returns listOf(other)

            val a = f.dispatcher.publish(f.event(key = "same"))
            val b = f.dispatcher.publish(f.event(key = "same", recipientId = other.id))

            b.duplicate shouldBe false
            (a.notificationId == b.notificationId) shouldBe false
        }

        "an in-app channel the user turned off is suppressed: not in the inbox, no signal" {
            val f = Fixture()
            f.preferences.upsert(
                NotificationPreference(recipient.id, NotificationIds.CASE_ADDED, NotificationIds.IN_APP, false),
                clock.instant(),
            )

            val receipt = f.dispatcher.publish(f.event())

            val inApp = f.deliveryOf(receipt.notificationId, NotificationIds.IN_APP)
            inApp.state shouldBe NotificationDeliveryState.SUPPRESSED
            inApp.reasonCode shouldBe NotificationReasonCodes.USER_DISABLED
            f.repository.countInbox(recipient.id, clock.instant()) shouldBe 0
            f.signals.isEmpty() shouldBe true
        }

        "turning in-app back on restores delivery for later events, without replaying the suppressed one" {
            val f = Fixture()
            f.preferences.upsert(
                NotificationPreference(recipient.id, NotificationIds.CASE_ADDED, NotificationIds.IN_APP, false),
                clock.instant(),
            )
            f.dispatcher.publish(f.event())
            f.preferences.delete(recipient.id, NotificationIds.CASE_ADDED.value, NotificationIds.IN_APP.value)

            f.dispatcher.publish(f.event())

            f.repository.countInbox(recipient.id, clock.instant()) shouldBe 1
        }

        "a throwing channel is recorded as a retryable failure with a safe code, and the inbox still gets the item" {
            val email = FakeEmail(send = { error("smtp password is hunter2") })
            val f = Fixture(email)

            val receipt = f.dispatcher.publish(f.event())

            val delivery = f.deliveryOf(receipt.notificationId, NotificationIds.EMAIL)
            delivery.state shouldBe NotificationDeliveryState.RETRYABLE_FAILURE
            delivery.attempts shouldBe 1
            delivery.reasonCode shouldBe NotificationReasonCodes.EXCEPTION
            f.deliveryOf(receipt.notificationId, NotificationIds.IN_APP).state shouldBe NotificationDeliveryState.ACCEPTED
            f.signals.size shouldBe 1
        }

        "an accepted e-mail delivery is recorded with its provider reference" {
            val email = FakeEmail(send = { NotificationDeliveryResult(NotificationDeliveryStatus.ACCEPTED, providerReference = "ref-1") })
            val f = Fixture(email)

            val receipt = f.dispatcher.publish(f.event())

            val delivery = f.deliveryOf(receipt.notificationId, NotificationIds.EMAIL)
            delivery.state shouldBe NotificationDeliveryState.ACCEPTED
            delivery.providerReference shouldBe "ref-1"
            email.calls shouldBe 1
        }

        "an e-mail the user turned off is not attempted" {
            val email = FakeEmail()
            val f = Fixture(email)
            f.preferences.upsert(
                NotificationPreference(recipient.id, NotificationIds.CASE_ADDED, NotificationIds.EMAIL, false),
                clock.instant(),
            )

            val receipt = f.dispatcher.publish(f.event())

            email.calls shouldBe 0
            f.deliveryOf(receipt.notificationId, NotificationIds.EMAIL).reasonCode shouldBe NotificationReasonCodes.USER_DISABLED
        }

        "failing to record a channel outcome does not fail the publication" {
            val f = Fixture(FakeEmail())
            f.repository.failUpdateDelivery = true

            val receipt = f.dispatcher.publish(f.event())

            receipt.duplicate shouldBe false
            f.signals.size shouldBe 1
        }
    })
