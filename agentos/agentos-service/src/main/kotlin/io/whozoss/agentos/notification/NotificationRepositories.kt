package io.whozoss.agentos.notification

import java.time.Instant
import java.util.UUID

/**
 * Persistence of notifications and their deliveries.
 *
 * Every read made for a user is keyed on that user, leaves out what expired or was deleted by the user, and lists only
 * the notifications whose in-app delivery was accepted. [findByIdempotencyKey] is the exception: idempotency must see a
 * notification even when it is not shown or was deleted.
 */
interface NotificationRepository {
    fun findByIdempotencyKey(
        recipientUserId: UUID,
        idempotencyKey: String,
    ): Notification?

    fun save(notification: Notification): Notification

    fun saveDelivery(delivery: NotificationDelivery): NotificationDelivery

    fun updateDelivery(delivery: NotificationDelivery): NotificationDelivery

    fun findDeliveries(notificationId: UUID): List<NotificationDelivery>

    /** The caller's notification, when it is not expired and its in-app delivery was accepted; null otherwise. */
    fun findVisible(
        userId: UUID,
        id: UUID,
        now: Instant,
    ): Notification?

    /**
     * Marks resolved (and read, when it was not) every unresolved notification recorded under [idempotencyKey], for
     * any recipient, and returns them as they are after the update. Visibility is not applied: it is the caller's call.
     */
    fun resolveByIdempotencyKey(
        idempotencyKey: String,
        now: Instant,
    ): List<Notification>

    /** Unread first, then newest first. */
    fun findInbox(
        userId: UUID,
        now: Instant,
        offset: Int,
        limit: Int,
    ): List<Notification>

    fun countInbox(
        userId: UUID,
        now: Instant,
    ): Int

    fun countUnread(
        userId: UUID,
        now: Instant,
    ): Int

    /** False when the notification does not exist, is another user's, expired or is not shown in the inbox. */
    fun markRead(
        userId: UUID,
        id: UUID,
        now: Instant,
    ): Boolean

    fun markAllRead(
        userId: UUID,
        now: Instant,
    ): Int

    /** Marks deleted the caller's notifications among [ids] that are visible in the inbox; returns the ids actually deleted. */
    fun softDelete(
        userId: UUID,
        ids: Collection<UUID>,
        now: Instant,
    ): List<UUID>

    /** Deletes up to [batch] expired notifications and their deliveries. */
    fun deleteExpired(
        now: Instant,
        batch: Int,
    ): Int
}

/**
 * Persistence of the explicit choices of users. There is no other write path than [upsert] and [delete]: reading the
 * catalog, publishing or resetting to the default never leaves a row behind.
 */
interface NotificationPreferenceRepository {
    fun findByUser(userId: UUID): List<NotificationPreference>

    fun upsert(
        preference: NotificationPreference,
        now: Instant,
    )

    fun delete(
        userId: UUID,
        typeId: String,
        channelId: String,
    )
}
