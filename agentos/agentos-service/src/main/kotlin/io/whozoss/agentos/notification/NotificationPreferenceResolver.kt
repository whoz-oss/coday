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
 * Precedence for a `(type, channel)`: the user's explicit choice, then the instance default an administrator set for
 * that pair, then the default of the category for that channel. A channel the category does not mention is off.
 * Whether the type is enabled and whether the channel is available are not defaults: they are gates, decided by
 * [io.whozoss.agentos.notification.admin.NotificationPolicySnapshot].
 */
@Component
class NotificationPreferenceResolver {
    /** The default for [channelId]: [instanceDefault] when an administrator set one, else that of [category]. */
    fun defaultEnabled(
        category: NotificationCategoryDescriptor,
        channelId: NotificationChannelId,
        instanceDefault: Boolean? = null,
    ): Boolean = instanceDefault ?: (category.defaultPolicyByChannel[channelId] == NotificationDefaultPolicy.OPT_OUT)

    /** What applies to the user: [userOverride] when they made a choice, else the default. */
    fun effective(
        category: NotificationCategoryDescriptor,
        channelId: NotificationChannelId,
        userOverride: Boolean?,
        instanceDefault: Boolean? = null,
    ): Boolean = userOverride ?: defaultEnabled(category, channelId, instanceDefault)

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

    private companion object {
        const val SUPER_ADMIN = "SUPER_ADMIN"
    }
}
