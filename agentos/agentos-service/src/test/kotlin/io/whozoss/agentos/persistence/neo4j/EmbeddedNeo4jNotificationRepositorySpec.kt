package io.whozoss.agentos.persistence.neo4j

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.notification.INBOX_RETENTION
import io.whozoss.agentos.notification.Notification
import io.whozoss.agentos.notification.NotificationDelivery
import io.whozoss.agentos.notification.NotificationDeliveryState
import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.notification.NotificationRepository
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.test.context.ActiveProfiles
import java.time.Instant
import java.util.UUID

/**
 * [NotificationRepository] against the embedded Neo4j harness: the inbox order and pagination, what is hidden
 * (expired, not accepted in-app, someone else's), the read marks, the cleanup and the idempotency constraint.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jNotificationRepositorySpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var repository: NotificationRepository

    @Autowired lateinit var driver: Driver

    private val mapper = ObjectMapper()
    private val now = Instant.parse("2026-12-01T10:00:00Z")

    private fun notification(
        userId: UUID,
        createdAt: Instant,
        key: String = "k-${UUID.randomUUID()}",
        expiresAt: Instant = createdAt.plus(INBOX_RETENTION),
        readAt: Instant? = null,
    ) = Notification(
        id = UUID.randomUUID(),
        recipientUserId = userId,
        typeId = NotificationIds.CASE_ADDED,
        entity = null,
        variables = mapper.createObjectNode().put("caseTitle", "T"),
        languageTag = null,
        createdAt = createdAt,
        expiresAt = expiresAt,
        readAt = readAt,
        idempotencyKey = key,
    )

    private fun delivery(
        notificationId: UUID,
        channelId: NotificationChannelId,
        state: NotificationDeliveryState,
    ) = NotificationDelivery(
        id = UUID.randomUUID(),
        notificationId = notificationId,
        channelId = channelId,
        state = state,
        attempts = 0,
        reasonCode = null,
        providerReference = null,
        createdAt = now,
        updatedAt = now,
    )

    /** Saves a notification with an accepted in-app delivery, i.e. one the inbox shows. */
    private fun shown(
        userId: UUID,
        createdAt: Instant,
        expiresAt: Instant = createdAt.plus(INBOX_RETENTION),
        readAt: Instant? = null,
    ): Notification =
        repository.save(notification(userId, createdAt, expiresAt = expiresAt, readAt = readAt)).also {
            repository.saveDelivery(delivery(it.id, NotificationIds.IN_APP, NotificationDeliveryState.ACCEPTED))
        }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "the inbox lists unread first, then newest first" {
            val user = UUID.randomUUID()
            val oldUnread = shown(user, now.minusSeconds(300))
            val newUnread = shown(user, now.minusSeconds(100))
            val oldRead = shown(user, now.minusSeconds(250), readAt = now.minusSeconds(10))
            val newRead = shown(user, now.minusSeconds(50), readAt = now.minusSeconds(10))

            repository.findInbox(user, now, 0, 10).map { it.id } shouldContainExactly
                listOf(newUnread.id, oldUnread.id, newRead.id, oldRead.id)
        }

        "the inbox is paginated by offset and limit, with the total counted separately" {
            val user = UUID.randomUUID()
            val all = (1..5).map { shown(user, now.minusSeconds(it * 10L)) }

            repository.findInbox(user, now, 0, 2).map { it.id } shouldContainExactly all.take(2).map { it.id }
            repository.findInbox(user, now, 2, 2).map { it.id } shouldContainExactly all.drop(2).take(2).map { it.id }
            repository.findInbox(user, now, 4, 2).map { it.id } shouldContainExactly listOf(all[4].id)
            repository.countInbox(user, now) shouldBe 5
        }

        "an expired notification is neither listed nor counted, read or not" {
            val user = UUID.randomUUID()
            shown(user, now.minus(INBOX_RETENTION).minusSeconds(60))
            shown(user, now.minus(INBOX_RETENTION).minusSeconds(60), readAt = now.minusSeconds(5))
            val fresh = shown(user, now.minusSeconds(60))

            repository.findInbox(user, now, 0, 10).map { it.id } shouldContainExactly listOf(fresh.id)
            repository.countInbox(user, now) shouldBe 1
            repository.countUnread(user, now) shouldBe 1
        }

        "a notification whose in-app delivery is not accepted is never listed nor counted" {
            val user = UUID.randomUUID()
            val suppressed = repository.save(notification(user, now.minusSeconds(20)))
            repository.saveDelivery(delivery(suppressed.id, NotificationIds.IN_APP, NotificationDeliveryState.SUPPRESSED))
            val bare = repository.save(notification(user, now.minusSeconds(10)))
            val shown = shown(user, now.minusSeconds(30))

            repository.findInbox(user, now, 0, 10).map { it.id } shouldContainExactly listOf(shown.id)
            repository.countUnread(user, now) shouldBe 1
            repository.markRead(user, suppressed.id, now) shouldBe false
            repository.markRead(user, bare.id, now) shouldBe false
        }

        "a user only sees their own notifications" {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val mine = shown(alice, now.minusSeconds(10))
            shown(bob, now.minusSeconds(10))

            repository.findInbox(alice, now, 0, 10).map { it.id } shouldContainExactly listOf(mine.id)
            repository.countUnread(alice, now) shouldBe 1
        }

        "markRead marks the user's own notification once, and keeps the first read time" {
            val user = UUID.randomUUID()
            val target = shown(user, now.minusSeconds(60))

            repository.markRead(user, target.id, now) shouldBe true
            repository.markRead(user, target.id, now.plusSeconds(60)) shouldBe true

            repository.findInbox(user, now, 0, 10).single().readAt shouldBe now
            repository.countUnread(user, now) shouldBe 0
        }

        "markRead of another user's notification, or an unknown one, is false and changes nothing" {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val bobs = shown(bob, now.minusSeconds(60))

            repository.markRead(alice, bobs.id, now) shouldBe false
            repository.markRead(alice, UUID.randomUUID(), now) shouldBe false

            repository.countUnread(bob, now) shouldBe 1
        }

        "markRead of an expired notification is false" {
            val user = UUID.randomUUID()
            val expired = shown(user, now.minus(INBOX_RETENTION).minusSeconds(60))

            repository.markRead(user, expired.id, now) shouldBe false
        }

        "markAllRead marks only the user's unread notifications and returns how many" {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            shown(alice, now.minusSeconds(30))
            shown(alice, now.minusSeconds(20))
            shown(alice, now.minusSeconds(10), readAt = now.minusSeconds(5))
            shown(bob, now.minusSeconds(10))

            repository.markAllRead(alice, now) shouldBe 2

            repository.countUnread(alice, now) shouldBe 0
            repository.countUnread(bob, now) shouldBe 1
            repository.markAllRead(alice, now) shouldBe 0
        }

        "softDelete returns only the caller's visible ids and hides them from every read" {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val mine = shown(alice, now.minusSeconds(10))
            val kept = shown(alice, now.minusSeconds(20))
            val bobs = shown(bob, now.minusSeconds(10))
            val expired = shown(alice, now.minus(INBOX_RETENTION).minusSeconds(60))
            val suppressed = repository.save(notification(alice, now.minusSeconds(30)))
            repository.saveDelivery(delivery(suppressed.id, NotificationIds.IN_APP, NotificationDeliveryState.SUPPRESSED))

            val deleted =
                repository.softDelete(alice, listOf(mine.id, bobs.id, expired.id, suppressed.id, UUID.randomUUID()), now)

            deleted shouldContainExactly listOf(mine.id)
            repository.findInbox(alice, now, 0, 10).map { it.id } shouldContainExactly listOf(kept.id)
            repository.countInbox(alice, now) shouldBe 1
            repository.countUnread(alice, now) shouldBe 1
            repository.findVisible(alice, mine.id, now) shouldBe null
            repository.markRead(alice, mine.id, now) shouldBe false
            repository.countUnread(bob, now) shouldBe 1
        }

        "softDelete of an already deleted notification returns nothing, and an empty list is a no-op" {
            val user = UUID.randomUUID()
            val target = shown(user, now.minusSeconds(10))

            repository.softDelete(user, listOf(target.id), now) shouldContainExactly listOf(target.id)
            repository.softDelete(user, listOf(target.id), now.plusSeconds(60)) shouldBe emptyList()
            repository.softDelete(user, emptyList(), now) shouldBe emptyList()
        }

        "markAllRead leaves a deleted notification alone" {
            val user = UUID.randomUUID()
            val deleted = shown(user, now.minusSeconds(10))
            shown(user, now.minusSeconds(20))
            repository.softDelete(user, listOf(deleted.id), now)

            repository.markAllRead(user, now) shouldBe 1
        }

        "a deleted notification is still found by its idempotency key, and purged at expiry" {
            val user = UUID.randomUUID()
            val target = shown(user, now.minusSeconds(10))
            repository.softDelete(user, listOf(target.id), now)

            repository.findByIdempotencyKey(user, target.idempotencyKey)?.id shouldBe target.id
            repository.findByIdempotencyKey(user, target.idempotencyKey)?.deletedAt shouldBe now
            repository.deleteExpired(now.plus(INBOX_RETENTION).plusSeconds(60), 10) shouldBe 1
            repository.findByIdempotencyKey(user, target.idempotencyKey) shouldBe null
        }

        "deleteExpired removes the expired notifications with their deliveries, and nothing else" {
            val user = UUID.randomUUID()
            val expired = shown(user, now.minus(INBOX_RETENTION).minusSeconds(60))
            val kept = shown(user, now.minusSeconds(60))

            repository.deleteExpired(now, 10) shouldBe 1

            repository.findDeliveries(expired.id) shouldBe emptyList()
            repository.findByIdempotencyKey(user, expired.idempotencyKey) shouldBe null
            repository.findDeliveries(kept.id).size shouldBe 1
            repository.findInbox(user, now, 0, 10).map { it.id } shouldContainExactly listOf(kept.id)
        }

        "deleteExpired honours the batch size" {
            val user = UUID.randomUUID()
            repeat(3) { shown(user, now.minus(INBOX_RETENTION).minusSeconds(60L + it)) }

            repository.deleteExpired(now, 2) shouldBe 2
            repository.deleteExpired(now, 2) shouldBe 1
            repository.deleteExpired(now, 2) shouldBe 0
        }

        "the idempotency key finds a notification even when it is hidden, and is unique per recipient" {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val hidden = repository.save(notification(alice, now, key = "same-key"))

            repository.findByIdempotencyKey(alice, "same-key")?.id shouldBe hidden.id
            repository.findByIdempotencyKey(bob, "same-key") shouldBe null
            repository.save(notification(bob, now, key = "same-key"))
            shouldThrow<DataIntegrityViolationException> { repository.save(notification(alice, now, key = "same-key")) }
        }

        "resolveByIdempotencyKey marks the notification resolved and read, once, and keeps the first read time" {
            val user = UUID.randomUUID()
            val target = repository.save(notification(user, now.minusSeconds(60), key = "agent.question:q1"))
            repository.saveDelivery(delivery(target.id, NotificationIds.IN_APP, NotificationDeliveryState.ACCEPTED))
            val alreadyRead = repository.save(notification(user, now.minusSeconds(50), key = "agent.question:q2", readAt = now.minusSeconds(40)))
            repository.saveDelivery(delivery(alreadyRead.id, NotificationIds.IN_APP, NotificationDeliveryState.ACCEPTED))

            val first = repository.resolveByIdempotencyKey("agent.question:q1", now)
            val second = repository.resolveByIdempotencyKey("agent.question:q1", now.plusSeconds(60))
            val read = repository.resolveByIdempotencyKey("agent.question:q2", now)

            first.single().id shouldBe target.id
            first.single().resolvedAt shouldBe now
            first.single().readAt shouldBe now
            second shouldBe emptyList()
            read.single().readAt shouldBe now.minusSeconds(40)
            read.single().resolvedAt shouldBe now
            repository.resolveByIdempotencyKey("unknown-key", now) shouldBe emptyList()
        }

        "findVisible answers only a notification of the user that is unexpired and accepted in-app" {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val mine = shown(alice, now.minusSeconds(10))
            val expired = shown(alice, now.minus(INBOX_RETENTION).minusSeconds(60))
            val suppressed = repository.save(notification(alice, now.minusSeconds(20)))
            repository.saveDelivery(delivery(suppressed.id, NotificationIds.IN_APP, NotificationDeliveryState.SUPPRESSED))
            val bare = repository.save(notification(alice, now.minusSeconds(30)))

            repository.findVisible(alice, mine.id, now)?.id shouldBe mine.id
            repository.findVisible(bob, mine.id, now) shouldBe null
            repository.findVisible(alice, expired.id, now) shouldBe null
            repository.findVisible(alice, suppressed.id, now) shouldBe null
            repository.findVisible(alice, bare.id, now) shouldBe null
            repository.findVisible(alice, UUID.randomUUID(), now) shouldBe null
        }

        "resolvedAt survives a round trip, and a notification that was never resolved has none" {
            val user = UUID.randomUUID()
            val unresolved = shown(user, now.minusSeconds(20))
            val resolved = repository.save(notification(user, now.minusSeconds(10), key = "k-resolved").copy(resolvedAt = now))
            repository.saveDelivery(delivery(resolved.id, NotificationIds.IN_APP, NotificationDeliveryState.ACCEPTED))

            repository.findVisible(user, unresolved.id, now)?.resolvedAt shouldBe null
            repository.findVisible(user, resolved.id, now)?.resolvedAt shouldBe now
        }

        "a delivery is unique per notification and channel" {
            val user = UUID.randomUUID()
            val saved = repository.save(notification(user, now))
            repository.saveDelivery(delivery(saved.id, NotificationIds.IN_APP, NotificationDeliveryState.ACCEPTED))

            shouldThrow<DataIntegrityViolationException> {
                repository.saveDelivery(delivery(saved.id, NotificationIds.IN_APP, NotificationDeliveryState.SUPPRESSED))
            }
        }
    }
}
