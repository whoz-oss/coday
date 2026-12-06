package io.whozoss.agentos.notification

import io.whozoss.agentos.notification.admin.NotificationChannelSetting
import io.whozoss.agentos.notification.admin.NotificationSettingRepository
import io.whozoss.agentos.notification.admin.NotificationTypeSetting
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import java.time.Instant
import java.util.UUID

/** In-memory [NotificationSettingRepository], for specs without a database. */
class InMemoryNotificationSettingRepository : NotificationSettingRepository {
    val channels = linkedMapOf<NotificationChannelId, NotificationChannelSetting>()
    val types = linkedMapOf<NotificationTypeId, NotificationTypeSetting>()

    override fun findChannelSettings() = channels.values.toList()

    override fun findTypeSettings() = types.values.toList()

    override fun saveChannelSetting(setting: NotificationChannelSetting) {
        channels[setting.channelId] = setting
    }

    override fun saveTypeSetting(setting: NotificationTypeSetting) {
        types[setting.typeId] = setting
    }
}

/** In-memory [NotificationRepository] with the visibility rules of the Neo4j one, for specs without a database. */
class InMemoryNotificationRepository : NotificationRepository {
    val notifications = linkedMapOf<UUID, Notification>()
    val deliveries = linkedMapOf<UUID, NotificationDelivery>()
    var failUpdateDelivery = false

    private fun visible(
        userId: UUID,
        now: Instant,
    ) = notifications.values.filter { n ->
        n.recipientUserId == userId &&
            n.expiresAt.isAfter(now) &&
            n.deletedAt == null &&
            deliveries.values.any {
                it.notificationId == n.id &&
                    it.channelId == NotificationIds.IN_APP &&
                    it.state == NotificationDeliveryState.ACCEPTED
            }
    }

    override fun findByIdempotencyKey(
        recipientUserId: UUID,
        idempotencyKey: String,
    ) = notifications.values.firstOrNull { it.recipientUserId == recipientUserId && it.idempotencyKey == idempotencyKey }

    override fun save(notification: Notification): Notification = notification.also { notifications[it.id] = it }

    override fun saveDelivery(delivery: NotificationDelivery): NotificationDelivery = delivery.also { deliveries[it.id] = it }

    override fun updateDelivery(delivery: NotificationDelivery): NotificationDelivery {
        check(!failUpdateDelivery) { "store down" }
        return delivery.also { deliveries[it.id] = it }
    }

    override fun findDeliveries(notificationId: UUID) = deliveries.values.filter { it.notificationId == notificationId }

    override fun findVisible(
        userId: UUID,
        id: UUID,
        now: Instant,
    ) = visible(userId, now).firstOrNull { it.id == id }

    override fun resolveByIdempotencyKey(
        idempotencyKey: String,
        now: Instant,
    ): List<Notification> =
        notifications.values
            .filter { it.idempotencyKey == idempotencyKey && it.resolvedAt == null }
            .map { it.copy(resolvedAt = now, readAt = it.readAt ?: now) }
            .onEach { notifications[it.id] = it }

    override fun findInbox(
        userId: UUID,
        now: Instant,
        offset: Int,
        limit: Int,
    ) = visible(userId, now)
        .sortedWith(compareBy<Notification> { it.readAt != null }.thenByDescending { it.createdAt })
        .drop(offset)
        .take(limit)

    override fun countInbox(
        userId: UUID,
        now: Instant,
    ) = visible(userId, now).size

    override fun countUnread(
        userId: UUID,
        now: Instant,
    ) = visible(userId, now).count { it.readAt == null }

    override fun markRead(
        userId: UUID,
        id: UUID,
        now: Instant,
    ): Boolean {
        val target = visible(userId, now).firstOrNull { it.id == id } ?: return false
        notifications[id] = target.copy(readAt = target.readAt ?: now)
        return true
    }

    override fun markAllRead(
        userId: UUID,
        now: Instant,
    ): Int {
        val unread = visible(userId, now).filter { it.readAt == null }
        unread.forEach { notifications[it.id] = it.copy(readAt = now) }
        return unread.size
    }

    override fun softDelete(
        userId: UUID,
        ids: Collection<UUID>,
        now: Instant,
    ): List<UUID> {
        val targets = visible(userId, now).filter { it.id in ids }
        targets.forEach { notifications[it.id] = it.copy(deletedAt = now) }
        return targets.map { it.id }
    }

    override fun deleteExpired(
        now: Instant,
        batch: Int,
    ): Int {
        val expired = notifications.values.filter { !it.expiresAt.isAfter(now) }.take(batch)
        expired.forEach { n ->
            notifications.remove(n.id)
            deliveries.values.removeIf { it.notificationId == n.id }
        }
        return expired.size
    }
}

/** In-memory [NotificationPreferenceRepository]. */
class InMemoryNotificationPreferenceRepository : NotificationPreferenceRepository {
    val rows = mutableListOf<NotificationPreference>()

    override fun findByUser(userId: UUID) = rows.filter { it.userId == userId }

    override fun upsert(
        preference: NotificationPreference,
        now: Instant,
    ) {
        rows.removeIf { it.userId == preference.userId && it.typeId == preference.typeId && it.channelId == preference.channelId }
        rows += preference
    }

    override fun delete(
        userId: UUID,
        typeId: String,
        channelId: String,
    ) {
        rows.removeIf { it.userId == userId && it.typeId.value == typeId && it.channelId.value == channelId }
    }
}
