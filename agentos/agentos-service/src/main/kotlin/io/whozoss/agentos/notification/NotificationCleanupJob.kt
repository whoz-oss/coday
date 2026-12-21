package io.whozoss.agentos.notification

import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant

/**
 * Deletes the notifications past their retention, read or not, with their deliveries. Expired notifications are
 * already invisible to every read: this only reclaims the storage.
 */
@Component
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationCleanupJob(
    private val repository: NotificationRepository,
    private val clock: Clock,
) {
    @Scheduled(
        fixedDelayString = "\${agentos.notifications.cleanup-interval-ms:3600000}",
        initialDelayString = "\${agentos.notifications.cleanup-initial-delay-ms:60000}",
    )
    fun cleanup() {
        try {
            runBatches()
        } catch (e: Exception) {
            // A sweep must never die: the next tick runs again.
            // safe: notification store failure, no content in the query
            logger.error(e) { "[NotificationCleanup] sweep failed" }
        }
    }

    /** Deletes expired notifications by batches of [BATCH_SIZE] until none is left; returns how many went. */
    fun runBatches(): Int {
        var total = 0
        do {
            val deleted = repository.deleteExpired(Instant.now(clock), BATCH_SIZE)
            total += deleted
        } while (deleted >= BATCH_SIZE)
        if (total > 0) logger.info { "[NotificationCleanup] deleted $total expired notification(s)" }
        return total
    }

    companion object : KLogging() {
        const val BATCH_SIZE = 1000
    }
}
