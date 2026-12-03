package io.whozoss.agentos.notification

import io.whozoss.agentos.notification.admin.NotificationInstancePolicy
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationEvent
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Writes a notification and the delivery record of each channel its type allows, in one transaction. A separate bean
 * from [NotificationDispatcher] so that the transaction boundary is not lost to a self-invocation.
 *
 * No channel I/O here: a delivery that is eligible but not accepted yet is stored as a retryable failure with zero
 * attempts, and [NotificationDispatcher] attempts it after the commit.
 *
 * The instance policy is read once per notification, with no cache. A notification of a type the administrator turned
 * off is still recorded (idempotency, and the receipt contract of producers), with every delivery suppressed: nothing
 * reaches the inbox and nothing is replayed when the type is turned on again.
 */
@Service
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationRecorder(
    private val repository: NotificationRepository,
    private val preferenceRepository: NotificationPreferenceRepository,
    private val catalog: NotificationCatalogRegistry,
    private val instancePolicy: NotificationInstancePolicy,
    private val resolver: NotificationPreferenceResolver,
    private val clock: Clock,
) {
    /** The notification already recorded for this recipient and key, if any. */
    fun findDuplicate(event: NotificationEvent): RecordedNotification? =
        repository.findByIdempotencyKey(event.recipientUserId, event.idempotencyKey)?.let { existing ->
            RecordedNotification(existing, repository.findDeliveries(existing.id), duplicate = true)
        }

    @Transactional
    fun record(event: NotificationEvent): RecordedNotification = findDuplicate(event) ?: recordNew(event)

    /** Runs inside the transaction of [record], which is the only caller. */
    private fun recordNew(event: NotificationEvent): RecordedNotification {
        val type =
            requireNotNull(catalog.type(event.typeId)) { "Unknown notification type '${event.typeId.value}'" }
        val category =
            requireNotNull(catalog.category(type.categoryId)) { "Unknown category of '${type.id.value}'" }
        val now = Instant.now(clock)
        val notification =
            repository.save(
                Notification(
                    id = UUID.randomUUID(),
                    recipientUserId = event.recipientUserId,
                    typeId = event.typeId,
                    entity = event.entity,
                    variables = event.variables,
                    languageTag = event.languageTag,
                    createdAt = now,
                    expiresAt = now.plus(INBOX_RETENTION),
                    readAt = null,
                    idempotencyKey = event.idempotencyKey,
                ),
            )

        val overrides =
            preferenceRepository
                .findByUser(event.recipientUserId)
                .filter { it.typeId == event.typeId }
                .associate { it.channelId to it.enabled }
        val policy = instancePolicy.snapshot()

        val deliveries =
            type.allowedChannels.sortedBy { it.value }.map { channelId ->
                val (state, reason) =
                    when {
                        !policy.isTypeEnabled(type.id) -> NotificationDeliveryState.SUPPRESSED to NotificationReasonCodes.TYPE_DISABLED
                        !policy.isChannelAvailable(channelId) ->
                            NotificationDeliveryState.SUPPRESSED to NotificationReasonCodes.CHANNEL_UNAVAILABLE
                        !resolver.effective(category, channelId, overrides[channelId], policy.instanceDefault(type.id, channelId)) ->
                            NotificationDeliveryState.SUPPRESSED to NotificationReasonCodes.USER_DISABLED
                        channelId == NotificationIds.IN_APP -> NotificationDeliveryState.ACCEPTED to null
                        else -> NotificationDeliveryState.RETRYABLE_FAILURE to null
                    }
                repository.saveDelivery(newDelivery(notification.id, channelId, state, reason, now))
            }
        return RecordedNotification(notification, deliveries, duplicate = false)
    }

    private fun newDelivery(
        notificationId: UUID,
        channelId: NotificationChannelId,
        state: NotificationDeliveryState,
        reason: String?,
        now: Instant,
    ) = NotificationDelivery(
        id = UUID.randomUUID(),
        notificationId = notificationId,
        channelId = channelId,
        state = state,
        attempts = if (state == NotificationDeliveryState.ACCEPTED) 1 else 0,
        reasonCode = reason,
        providerReference = null,
        createdAt = now,
        updatedAt = now,
    )
}
