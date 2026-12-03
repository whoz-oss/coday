package io.whozoss.agentos.notification

/**
 * Closes the actionable notifications recorded under an idempotency key: marks them resolved (and read) for their
 * recipient, keeps their id and place in the inbox, and tells the recipient's stream that they changed.
 *
 * Service-side on purpose, not in the SDK: no plugin needs it yet.
 */
fun interface NotificationResolver {
    /** Returns how many notifications were resolved by this call: 0 when none was recorded or all were already. */
    fun resolve(idempotencyKey: String): Int
}
