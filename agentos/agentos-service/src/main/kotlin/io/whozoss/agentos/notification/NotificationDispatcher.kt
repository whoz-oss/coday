package io.whozoss.agentos.notification

import io.whozoss.agentos.notification.admin.NotificationInstancePolicy
import io.whozoss.agentos.notification.admin.NotificationPolicySnapshot
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.notification.channel.NotificationChannelRegistry
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.sdk.notification.NotificationPublishReceipt
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryRequest
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryResult
import io.whozoss.agentos.sdk.notification.channel.NotificationDeliveryStatus
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/**
 * The producer-facing publisher. Producers give a type, a recipient, an entity and semantic variables; the catalog, the
 * preferences and the channels are resolved here and never seen by them.
 *
 * 1. The type and the recipient must exist ([IllegalArgumentException] otherwise).
 * 2. [NotificationRecorder] stores the notification and one delivery per allowed channel. A key already recorded for
 *    the recipient returns the original notification as a duplicate, with no side effect.
 * 3. Each channel other than the inbox is attempted on its own: a failing one is recorded as a retryable failure
 *    (with a safe reason code, never the exception message) and neither blocks the others nor touches the inbox item.
 *    There is no retry loop yet: no such channel exists in this lot. The channel receives the configuration the
 *    administrator stored for it (decrypted, never logged), or null when none is stored.
 * 4. When the inbox delivery was accepted, the recipient's stream is woken up.
 *
 * It is also the [NotificationResolver]: resolving a key marks the notifications recorded under it, and wakes the
 * stream of the recipients who can see them with an update signal.
 */
@Service
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationDispatcher(
    private val catalog: NotificationCatalogRegistry,
    private val userService: UserService,
    private val recorder: NotificationRecorder,
    private val repository: NotificationRepository,
    private val channelRegistry: NotificationChannelRegistry,
    private val instancePolicy: NotificationInstancePolicy,
    private val broadcaster: NotificationBroadcaster,
    private val clock: Clock,
) : NotificationEventPublisher,
    NotificationResolver {
    override fun publish(event: NotificationEvent): NotificationPublishReceipt {
        requireNotNull(catalog.type(event.typeId)) { "Unknown notification type '${event.typeId.value}'" }
        requireNotNull(userService.findByIds(listOf(event.recipientUserId)).firstOrNull()) {
            "Unknown notification recipient ${event.recipientUserId}"
        }

        val recorded =
            try {
                recorder.record(event)
            } catch (e: DataIntegrityViolationException) {
                // A concurrent publication of the same key won the unique constraint: it is the original.
                recorder.findDuplicate(event) ?: throw e
            }
        return when {
            recorded.duplicate -> NotificationPublishReceipt(recorded.notification.id, duplicate = true)
            else -> deliver(event, recorded)
        }
    }

    /** Attempts the pending channels of a new notification, then wakes the recipient's stream if the inbox got it. */
    private fun deliver(
        event: NotificationEvent,
        recorded: RecordedNotification,
    ): NotificationPublishReceipt {
        val policy = instancePolicy.snapshot()
        val deliveries = recorded.deliveries.map { attempt(event, recorded, it, policy) }
        val inAppAccepted =
            deliveries.any { it.channelId == NotificationIds.IN_APP && it.state == NotificationDeliveryState.ACCEPTED }
        if (inAppAccepted) {
            broadcaster.publish(NotificationSignal(event.recipientUserId, recorded.notification.id))
        }
        return NotificationPublishReceipt(recorded.notification.id, duplicate = false)
    }

    override fun resolve(idempotencyKey: String): Int {
        val resolved = repository.resolveByIdempotencyKey(idempotencyKey, Instant.now(clock))
        resolved.forEach { notification ->
            // Same rule as the creation signal: only a notification the recipient can see is worth a wake-up.
            val inApp =
                repository
                    .findDeliveries(notification.id)
                    .any { it.channelId == NotificationIds.IN_APP && it.state == NotificationDeliveryState.ACCEPTED }
            if (inApp) {
                broadcaster.publish(
                    NotificationSignal(notification.recipientUserId, notification.id, NotificationSignalKind.UPDATED),
                )
            }
        }
        return resolved.size
    }

    /** Attempts a delivery that was recorded as eligible and not yet tried; leaves every other one as recorded. */
    private fun attempt(
        event: NotificationEvent,
        recorded: RecordedNotification,
        delivery: NotificationDelivery,
        policy: NotificationPolicySnapshot,
    ): NotificationDelivery {
        val pending =
            delivery.state == NotificationDeliveryState.RETRYABLE_FAILURE &&
                delivery.attempts == 0 &&
                delivery.channelId != NotificationIds.IN_APP
        val channel = if (pending) channelRegistry.find(delivery.channelId) else null
        return when {
            channel == null -> delivery
            else -> {
                val result =
                    try {
                        channel.send(
                            NotificationDeliveryRequest(
                                notificationId = recorded.notification.id,
                                deliveryId = delivery.id,
                                recipientUserId = event.recipientUserId,
                                typeId = event.typeId,
                                entity = event.entity,
                                variables = event.variables,
                                languageTag = event.languageTag,
                                createdAt = recorded.notification.createdAt,
                                idempotencyKey = event.idempotencyKey,
                            ),
                            policy.configuration(delivery.channelId),
                        )
                    } catch (e: Exception) {
                        // Only the class goes to the log: the message may carry configuration or content.
                        logger.warn { "Channel '${delivery.channelId.value}' threw ${e::class.java.simpleName}" }
                        NotificationDeliveryResult(
                            NotificationDeliveryStatus.RETRYABLE_FAILURE,
                            reasonCode = NotificationReasonCodes.EXCEPTION,
                        )
                    }
                persist(delivery, result)
            }
        }
    }

    private fun persist(
        delivery: NotificationDelivery,
        result: NotificationDeliveryResult,
    ): NotificationDelivery {
        val updated =
            delivery.copy(
                state =
                    when (result.status) {
                        NotificationDeliveryStatus.ACCEPTED -> NotificationDeliveryState.ACCEPTED
                        NotificationDeliveryStatus.RETRYABLE_FAILURE -> NotificationDeliveryState.RETRYABLE_FAILURE
                        NotificationDeliveryStatus.PERMANENT_FAILURE -> NotificationDeliveryState.PERMANENT_FAILURE
                    },
                attempts = delivery.attempts + 1,
                reasonCode = result.reasonCode,
                providerReference = result.providerReference,
                updatedAt = Instant.now(clock),
            )
        return try {
            repository.updateDelivery(updated)
        } catch (e: Exception) {
            // The channel was attempted; failing to record the outcome must not fail the publication.
            logger.warn { "Could not record the outcome of channel '${delivery.channelId.value}': ${e::class.java.simpleName}" }
            updated
        }
    }

    companion object : KLogging()
}
