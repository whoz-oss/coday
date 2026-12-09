package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.persistence.Neo4jChildLinkService
import org.springframework.transaction.annotation.Transactional
import java.time.Instant
import java.util.UUID

/** Neo4j-backed [NotificationRepository]. The Cypher lives in the Spring Data repositories. */
open class Neo4jNotificationRepository(
    private val notificationNodeRepository: NotificationNodeNeo4jRepository,
    private val deliveryNodeRepository: NotificationDeliveryNodeNeo4jRepository,
    private val childLinkService: Neo4jChildLinkService,
    private val objectMapper: ObjectMapper,
) : NotificationRepository {
    override fun findByIdempotencyKey(
        recipientUserId: UUID,
        idempotencyKey: String,
    ): Notification? =
        notificationNodeRepository
            .findByIdempotencyKey(recipientUserId.toString(), idempotencyKey)
            ?.toDomain(objectMapper)

    @Transactional
    override fun save(notification: Notification): Notification =
        notificationNodeRepository
            .save(NotificationNode.fromDomain(notification, objectMapper))
            .also { node ->
                childLinkService.link("Notification", node.id, "User", node.recipientUserId, "TO_USER")
                if (node.entityType == CASE_ENTITY_TYPE && node.entityId != null) {
                    childLinkService.link("Notification", node.id, "Case", node.entityId, "ABOUT")
                }
            }.toDomain(objectMapper)

    @Transactional
    override fun saveDelivery(delivery: NotificationDelivery): NotificationDelivery =
        deliveryNodeRepository
            .save(NotificationDeliveryNode.fromDomain(delivery))
            .also { node ->
                childLinkService.link(
                    "NotificationDelivery",
                    node.id,
                    "Notification",
                    node.notificationId,
                    "FOR_NOTIFICATION",
                )
            }.toDomain()

    override fun updateDelivery(delivery: NotificationDelivery): NotificationDelivery =
        deliveryNodeRepository.save(NotificationDeliveryNode.fromDomain(delivery)).toDomain()

    override fun findDeliveries(notificationId: UUID): List<NotificationDelivery> =
        deliveryNodeRepository.findByNotificationId(notificationId.toString()).map { it.toDomain() }

    override fun findVisible(
        userId: UUID,
        id: UUID,
        now: Instant,
    ): Notification? =
        notificationNodeRepository.findVisible(userId.toString(), id.toString(), now)?.toDomain(objectMapper)

    @Transactional
    override fun resolveByIdempotencyKey(
        idempotencyKey: String,
        now: Instant,
    ): List<Notification> =
        notificationNodeRepository.resolveByIdempotencyKey(idempotencyKey, now).map { it.toDomain(objectMapper) }

    override fun findInbox(
        userId: UUID,
        now: Instant,
        offset: Int,
        limit: Int,
    ): List<Notification> =
        notificationNodeRepository.findInbox(userId.toString(), now, offset, limit).map { it.toDomain(objectMapper) }

    override fun countInbox(
        userId: UUID,
        now: Instant,
    ): Int = notificationNodeRepository.countInbox(userId.toString(), now)

    override fun countUnread(
        userId: UUID,
        now: Instant,
    ): Int = notificationNodeRepository.countUnread(userId.toString(), now)

    @Transactional
    override fun markRead(
        userId: UUID,
        id: UUID,
        now: Instant,
    ): Boolean = notificationNodeRepository.markRead(userId.toString(), id.toString(), now) > 0

    @Transactional
    override fun markAllRead(
        userId: UUID,
        now: Instant,
    ): Int = notificationNodeRepository.markAllRead(userId.toString(), now)

    @Transactional
    override fun softDelete(
        userId: UUID,
        ids: Collection<UUID>,
        now: Instant,
    ): List<UUID> =
        when {
            ids.isEmpty() -> emptyList()
            else ->
                notificationNodeRepository
                    .softDelete(userId.toString(), ids.map { it.toString() }, now)
                    .map { UUID.fromString(it) }
        }

    @Transactional
    override fun deleteExpired(
        now: Instant,
        batch: Int,
    ): Int = notificationNodeRepository.deleteExpired(now, batch)

    private companion object {
        const val CASE_ENTITY_TYPE = "Case"
    }
}

/** Neo4j-backed [NotificationPreferenceRepository]. */
open class Neo4jNotificationPreferenceRepository(
    private val preferenceNodeRepository: NotificationPreferenceNodeNeo4jRepository,
) : NotificationPreferenceRepository {
    override fun findByUser(userId: UUID): List<NotificationPreference> =
        preferenceNodeRepository.findByUserId(userId.toString()).map { it.toDomain() }

    @Transactional
    override fun upsert(
        preference: NotificationPreference,
        now: Instant,
    ) {
        preferenceNodeRepository.upsert(
            userId = preference.userId.toString(),
            typeId = preference.typeId.value,
            channelId = preference.channelId.value,
            enabled = preference.enabled,
            now = now,
        )
    }

    @Transactional
    override fun delete(
        userId: UUID,
        typeId: String,
        channelId: String,
    ) {
        preferenceNodeRepository.deleteByTriple(userId.toString(), typeId, channelId)
    }
}
