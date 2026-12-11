package io.whozoss.agentos.notification

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.notification.catalog.CoreNotificationCatalogProvider
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.catalog.NotificationCatalogProvider
import io.whozoss.agentos.user.User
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

/** What deleting from the inbox does to the record, the counts and the stream. */
class NotificationInboxDeletionSpec :
    StringSpec({
        val mapper = ObjectMapper()
        val clock = Clock.fixed(Instant.parse("2026-12-03T10:00:00Z"), ZoneOffset.UTC)
        val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "u", email = "u")
        val other = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "o", email = "o")

        class Fixture {
            val repository = InMemoryNotificationRepository()
            val broadcaster = NotificationBroadcaster()
            val signals = mutableListOf<NotificationSignal>()
            val service: NotificationInboxService

            init {
                val pluginManager = mockk<PluginManager>()
                every { pluginManager.getExtensions(NotificationCatalogProvider::class.java) } returns emptyList()
                val catalog = NotificationCatalogRegistry(listOf(CoreNotificationCatalogProvider()), pluginManager)
                service =
                    NotificationInboxService(
                        repository,
                        catalog,
                        mockk<PermissionService>(relaxed = true),
                        mapper,
                        clock,
                        broadcaster,
                    )
                // Subscribed before any deletion: the flow replays nothing.
                CoroutineScope(Dispatchers.Unconfined).launch(start = CoroutineStart.UNDISPATCHED) {
                    broadcaster.events().collect { signals += it }
                }
            }

            /** A notification of [owner] with an accepted in-app delivery, i.e. one the inbox shows. */
            fun shown(owner: User = user): UUID {
                val now = clock.instant()
                val notification =
                    repository.save(
                        Notification(
                            id = UUID.randomUUID(),
                            recipientUserId = owner.id,
                            typeId = NotificationIds.CASE_ADDED,
                            entity = null,
                            variables = mapper.createObjectNode(),
                            languageTag = null,
                            createdAt = now.minusSeconds(60),
                            expiresAt = now.plus(INBOX_RETENTION),
                            readAt = null,
                            idempotencyKey = "k-${UUID.randomUUID()}",
                        ),
                    )
                repository.saveDelivery(
                    NotificationDelivery(
                        id = UUID.randomUUID(),
                        notificationId = notification.id,
                        channelId = NotificationIds.IN_APP,
                        state = NotificationDeliveryState.ACCEPTED,
                        attempts = 1,
                        reasonCode = null,
                        providerReference = null,
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
                return notification.id
            }
        }

        "deleting removes the notifications from the inbox and the counts, and returns how many" {
            val f = Fixture()
            val a = f.shown()
            val b = f.shown()
            val kept = f.shown()

            f.service.delete(user, listOf(a, b)).deleted shouldBe 2

            f.repository.findInbox(user.id, clock.instant(), 0, 10).map { it.id } shouldBe listOf(kept)
            f.repository.countInbox(user.id, clock.instant()) shouldBe 1
            f.repository.countUnread(user.id, clock.instant()) shouldBe 1
        }

        "a deleted notification is kept for idempotency" {
            val f = Fixture()
            val id = f.shown()
            val key =
                f.repository.notifications
                    .getValue(id)
                    .idempotencyKey

            f.service.delete(user, listOf(id))

            f.repository.findByIdempotencyKey(user.id, key)?.id shouldBe id
            f.repository.notifications
                .getValue(id)
                .deletedAt shouldBe clock.instant()
        }

        "one update signal per deleted id, none for an ignored id" {
            val f = Fixture()
            val mine = f.shown()
            val theirs = f.shown(other)
            val unknown = UUID.randomUUID()

            f.service.delete(user, listOf(mine, theirs, unknown)).deleted shouldBe 1

            f.signals shouldBe listOf(NotificationSignal(user.id, mine, NotificationSignalKind.UPDATED))
            f.repository.countUnread(other.id, clock.instant()) shouldBe 1
        }

        "an already deleted id is ignored the second time" {
            val f = Fixture()
            val id = f.shown()
            f.service.delete(user, listOf(id))
            f.signals.clear()

            f.service.delete(user, listOf(id)).deleted shouldBe 0

            f.signals.isEmpty() shouldBe true
        }

        "an empty list deletes nothing and emits nothing" {
            val f = Fixture()
            f.shown()

            f.service.delete(user, emptyList()).deleted shouldBe 0

            f.signals.isEmpty() shouldBe true
            f.repository.countInbox(user.id, clock.instant()) shouldBe 1
        }

        "duplicate ids are counted once" {
            val f = Fixture()
            val id = f.shown()

            f.service.delete(user, listOf(id, id, id)).deleted shouldBe 1

            f.signals.size shouldBe 1
        }

        "more than 100 distinct ids is refused and nothing is deleted" {
            val f = Fixture()
            val id = f.shown()

            shouldThrow<BadRequestException> {
                f.service.delete(user, listOf(id) + (1..NotificationInboxService.MAX_DELETE).map { UUID.randomUUID() })
            }

            f.repository.countInbox(user.id, clock.instant()) shouldBe 1
            f.signals.isEmpty() shouldBe true
        }

        "exactly 100 ids is accepted" {
            val f = Fixture()

            f.service
                .delete(
                    user,
                    (1..NotificationInboxService.MAX_DELETE).map { UUID.randomUUID() },
                ).deleted shouldBe 0
        }
    })
