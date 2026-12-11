package io.whozoss.agentos.notification

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.user.User
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * What a user reads of their own inbox. Every method takes the authenticated [User]: no route lets a caller name
 * another one.
 */
@Service
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationInboxService(
    private val repository: NotificationRepository,
    private val catalog: NotificationCatalogRegistry,
    private val permissionService: PermissionService,
    private val objectMapper: ObjectMapper,
    private val clock: Clock,
    private val broadcaster: NotificationBroadcaster,
) {
    fun list(
        user: User,
        offset: Int?,
        limit: Int?,
    ): NotificationPageDto {
        val safeOffset = (offset ?: 0).coerceAtLeast(0)
        val safeLimit = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val now = Instant.now(clock)
        val notifications = repository.findInbox(user.id, now, safeOffset, safeLimit)
        val total = repository.countInbox(user.id, now)
        return NotificationPageDto(
            items = notifications.map { toItem(user, it) },
            unreadCount = repository.countUnread(user.id, now),
            hasMore = safeOffset + notifications.size < total,
        )
    }

    fun unreadCount(user: User): NotificationUnreadCountDto =
        NotificationUnreadCountDto(repository.countUnread(user.id, Instant.now(clock)))

    /** @throws ResourceNotFoundException when the notification is not the caller's, unknown, expired or not shown. */
    fun get(
        user: User,
        id: UUID,
    ): NotificationItemDto {
        val notification =
            repository.findVisible(user.id, id, Instant.now(clock))
                ?: throw ResourceNotFoundException("Notification not found")
        return toItem(user, notification)
    }

    /** @throws ResourceNotFoundException when the notification is not the caller's, unknown or expired. */
    fun markRead(
        user: User,
        id: UUID,
    ) {
        if (!repository.markRead(user.id, id, Instant.now(clock))) {
            throw ResourceNotFoundException("Notification not found")
        }
    }

    fun markAllRead(user: User): NotificationMarkAllReadDto =
        NotificationMarkAllReadDto(repository.markAllRead(user.id, Instant.now(clock)))

    /**
     * Deletes the caller's notifications among [ids]; an id that is not theirs, unknown, expired or already deleted is
     * ignored. Each deleted id is signalled as updated, so that the other tabs reload and a pending card is dropped.
     *
     * @throws BadRequestException above [MAX_DELETE] distinct ids.
     */
    fun delete(
        user: User,
        ids: List<UUID>,
    ): NotificationDeleteResultDto {
        val distinctIds = ids.distinct()
        if (distinctIds.size > MAX_DELETE) {
            throw BadRequestException("At most $MAX_DELETE notifications can be deleted at once")
        }
        val deleted =
            when {
                distinctIds.isEmpty() -> emptyList()
                else -> repository.softDelete(user.id, distinctIds, Instant.now(clock))
            }
        deleted.forEach { broadcaster.publish(NotificationSignal(user.id, it, NotificationSignalKind.UPDATED)) }
        return NotificationDeleteResultDto(deleted.size)
    }

    private fun toItem(
        user: User,
        notification: Notification,
    ): NotificationItemDto {
        val type = catalog.type(notification.typeId)
        val canSeeEntity = notification.entity?.let { canRead(user, it.type, it.id) } ?: true
        return NotificationItemDto(
            id = notification.id,
            typeId = notification.typeId.value,
            // A type that is no longer registered must not fail the read of the whole inbox.
            title = type?.title ?: notification.typeId.value,
            createdAt = notification.createdAt,
            readAt = notification.readAt,
            resolvedAt = notification.resolvedAt,
            expiresAt = notification.expiresAt,
            entity = notification.entity?.takeIf { canSeeEntity }?.let { NotificationEntityDto(it.type, it.id) },
            // Access lost since the notification was sent: nothing that names the case, its title or who added whom.
            variables = if (canSeeEntity) notification.variables else objectMapper.createObjectNode(),
        )
    }

    /** Only a case carries an access rule today; any other entity type is hidden rather than assumed readable. */
    private fun canRead(
        user: User,
        entityType: String,
        entityId: UUID,
    ): Boolean =
        when (entityType) {
            EntityType.CASE.label -> {
                permissionService.hasPermission(user.id.toString(), EntityType.CASE, entityId.toString(), Action.READ)
            }

            else -> {
                false
            }
        }

    companion object {
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 100
        const val MAX_DELETE = 100
    }
}
