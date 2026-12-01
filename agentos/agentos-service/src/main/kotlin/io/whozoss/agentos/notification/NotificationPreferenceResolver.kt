package io.whozoss.agentos.notification

import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCategoryDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationDefaultPolicy
import io.whozoss.agentos.sdk.notification.catalog.NotificationTypeDescriptor
import io.whozoss.agentos.user.User
import org.springframework.stereotype.Component

/**
 * Decides what a user receives and sees. Pure: no lookup, no write, so that it is the same function for the catalog
 * view and for the delivery.
 *
 * Precedence for a `(type, channel)`: the user's explicit choice, then the instance default (administration lot, no
 * source yet), then the default of the category for that channel. A channel the category does not mention is off.
 */
@Component
class NotificationPreferenceResolver {
    /** The default of [category] for [channelId], before any choice of the user. */
    fun defaultEnabled(
        category: NotificationCategoryDescriptor,
        channelId: NotificationChannelId,
    ): Boolean = instanceDefault(category, channelId) ?: (category.defaultPolicyByChannel[channelId] == NotificationDefaultPolicy.OPT_OUT)

    /** What applies to the user: [userOverride] when they made a choice, else the default. */
    fun effective(
        category: NotificationCategoryDescriptor,
        channelId: NotificationChannelId,
        userOverride: Boolean?,
    ): Boolean = userOverride ?: defaultEnabled(category, channelId)

    /**
     * Whether the user is shown [type] in the catalog. Without a condition it is. `SUPER_ADMIN` is evaluated; any other
     * role fails closed. An entity permission cannot be evaluated without an entity: it only applies at delivery time,
     * so it does not hide the type.
     */
    fun isVisible(
        type: NotificationTypeDescriptor,
        user: User,
    ): Boolean {
        val visibility = type.visibility
        return when (visibility?.requiredRole) {
            null -> true
            SUPER_ADMIN -> user.isAdmin
            else -> false
        }
    }

    /** Slot of the administration lot: the instance default of a category for a channel. None yet. */
    @Suppress("UNUSED_PARAMETER")
    private fun instanceDefault(
        category: NotificationCategoryDescriptor,
        channelId: NotificationChannelId,
    ): Boolean? = null

    private companion object {
        const val SUPER_ADMIN = "SUPER_ADMIN"
    }
}
