package io.whozoss.agentos.notification

import java.time.Instant
import java.util.UUID

/**
 * Persistence of notifications and their deliveries.
 *
 * Every read made for a user is keyed on that user, leaves out what expired, and lists only the notifications whose
 * in-app delivery was accepted. [findByIdempotencyKey] is the exception: idempotency must see a notification even when
 * it is not shown.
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
