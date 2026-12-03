package io.whozoss.agentos.caseEvent

import org.springframework.stereotype.Component
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-local presence count of the global-stream connections of each user, across all their tabs/devices.
 *
 * Nothing consults it today ([isActive] has no caller). A future channel that pushes outside the app (a real Web Push) may use
 * it to reduce noise, never to skip persisting or delivering a notification: the inbox stays the record. Multi-tab safe (a count,
 * not a boolean): closing one tab while another stays open must not flip the user back to "no active session."
 */
@Component
class ActiveCompanionSessionRegistry {
    private val counts = ConcurrentHashMap<UUID, AtomicInteger>()

    fun markConnected(userId: UUID) {
        counts.computeIfAbsent(userId) { AtomicInteger(0) }.incrementAndGet()
    }

    fun markDisconnected(userId: UUID) {
        // Returning null from the remapping function atomically removes the entry —
        // avoids a separate check-then-remove race between two disconnecting tabs.
        counts.computeIfPresent(userId) { _, count ->
            if (count.decrementAndGet() <= 0) null else count
        }
    }

    fun isActive(userId: UUID): Boolean = (counts[userId]?.get() ?: 0) > 0
}
