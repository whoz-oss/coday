package io.whozoss.agentos.notification

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.notification.admin.NotificationInstancePolicy
import io.whozoss.agentos.notification.catalog.CoreNotificationCatalogProvider
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.notification.channel.InAppNotificationChannel
import io.whozoss.agentos.notification.channel.NotificationChannelRegistry
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCatalogProvider
import io.whozoss.agentos.sdk.notification.channel.NotificationChannel
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.pf4j.PluginManager
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** The service-side [NotificationResolver]: what resolving a key does to the record and to the stream. */
class NotificationResolutionSpec :
    StringSpec({
        val mapper = ObjectMapper()
        val clock = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC)
        val recipient = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "r", email = "r")
        val caseId = UUID.randomUUID()

        class Fixture {
            val repository = InMemoryNotificationRepository()
            val preferences = InMemoryNotificationPreferenceRepository()
            val broadcaster = NotificationBroadcaster()
            val signals = mutableListOf<NotificationSignal>()
            private val userService = mockk<UserService>()
            private val pluginManager = mockk<PluginManager>()
            val dispatcher: NotificationDispatcher

            init {
                every { userService.findByIds(listOf(recipient.id)) } returns listOf(recipient)
                every { pluginManager.getExtensions(NotificationChannel::class.java) } returns emptyList()
                every { pluginManager.getExtensions(NotificationCatalogProvider::class.java) } returns emptyList()
                val catalog = NotificationCatalogRegistry(listOf(CoreNotificationCatalogProvider()), pluginManager)
                val channels = NotificationChannelRegistry(listOf(InAppNotificationChannel()), pluginManager)
                val policy = NotificationInstancePolicy(channels, InMemoryNotificationSettingRepository())
                val recorder =
                    NotificationRecorder(
                        repository,
                        preferences,
                        catalog,
                        policy,
                        NotificationPreferenceResolver(),
                        clock,
                    )
                dispatcher =
                    NotificationDispatcher(
                        catalog,
                        userService,
                        recorder,
                        repository,
                        channels,
                        policy,
                        broadcaster,
                        clock,
                    )
                // Subscribed before any publication: the flow replays nothing.
                CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster.events().collect { signals += it }
                }
            }

            fun publish(
                key: String,
                typeId: NotificationTypeId = NotificationIds.AGENT_QUESTION,
            ) = dispatcher
                .publish(
                    NotificationEvent(
                        typeId = typeId,
                        recipientUserId = recipient.id,
                        entity = NotificationEntityReference("Case", caseId),
                        variables = mapper.createObjectNode(),
                        occurredAt = clock.instant(),
                        idempotencyKey = key,
                    ),
                ).notificationId
        }

        "resolving a key sets resolvedAt and readAt, keeps the id, and emits one update signal" {
            val f = Fixture()
            val id = f.publish("agent.question:q1")
            f.signals.clear()

            f.dispatcher.resolve("agent.question:q1") shouldBe 1

            val stored = f.repository.notifications.getValue(id)
            stored.resolvedAt shouldBe clock.instant()
            stored.readAt shouldBe clock.instant()
            f.signals shouldBe listOf(NotificationSignal(recipient.id, id, NotificationSignalKind.UPDATED))
            f.repository.findInbox(recipient.id, clock.instant(), 0, 10).map { it.id } shouldBe listOf(id)
        }

        "a second resolution returns 0 and emits nothing" {
            val f = Fixture()
            f.publish("agent.question:q1")
            f.dispatcher.resolve("agent.question:q1")
            f.signals.clear()

            f.dispatcher.resolve("agent.question:q1") shouldBe 0

            f.signals.isEmpty() shouldBe true
        }

        "an unknown key resolves nothing" {
            val f = Fixture()
            f.publish("agent.question:q1")
            f.signals.clear()

            f.dispatcher.resolve("agent.question:other") shouldBe 0

            f.signals.isEmpty() shouldBe true
        }

        "an item that was already read keeps its first read time" {
            val f = Fixture()
            val id = f.publish("agent.question:q1")
            val readAt = clock.instant().minusSeconds(120)
            f.repository.notifications[id] =
                f.repository.notifications
                    .getValue(id)
                    .copy(readAt = readAt)

            f.dispatcher.resolve("agent.question:q1") shouldBe 1

            f.repository.notifications
                .getValue(id)
                .readAt shouldBe readAt
            f.repository.notifications
                .getValue(id)
                .resolvedAt shouldBe clock.instant()
        }

        "an item the recipient turned off on in-app is resolved, with no signal, and still counts as resolved" {
            val f = Fixture()
            f.preferences.upsert(
                NotificationPreference(recipient.id, NotificationIds.AGENT_QUESTION, NotificationIds.IN_APP, false),
                clock.instant(),
            )
            val id = f.publish("agent.question:q1")
            f.signals.clear()

            f.dispatcher.resolve("agent.question:q1") shouldBe 1

            f.repository.notifications
                .getValue(id)
                .resolvedAt shouldBe clock.instant()
            f.signals.isEmpty() shouldBe true
        }
    })
