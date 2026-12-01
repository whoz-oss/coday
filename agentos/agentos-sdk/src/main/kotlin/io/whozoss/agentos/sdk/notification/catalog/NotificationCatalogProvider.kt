package io.whozoss.agentos.sdk.notification.catalog

import io.whozoss.agentos.sdk.notification.NotificationCategoryId
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import org.pf4j.ExtensionPoint

/** Default preference policy inherited by the types in a category. */
enum class NotificationDefaultPolicy {
    OPT_IN,
    OPT_OUT,
}

/**
 * Optional machine-readable visibility guard. The service evaluates the required role or
 * entity permission for the authenticated user; plugin metadata does not carry executable code.
 */
data class NotificationVisibility(
    val requiredRole: String? = null,
    val requiredEntityPermission: String? = null,
)

/** User-facing grouping and default policy for each channel used by this category. */
data class NotificationCategoryDescriptor(
    val id: NotificationCategoryId,
    val title: String,
    val description: String,
    val defaultPolicyByChannel: Map<NotificationChannelId, NotificationDefaultPolicy>,
    val subgroup: String? = null,
)

/** Stable, user-facing notification type registered by code or a plugin. */
data class NotificationTypeDescriptor(
    val id: NotificationTypeId,
    val categoryId: NotificationCategoryId,
    val title: String,
    val description: String,
    val allowedChannels: Set<NotificationChannelId>,
    val visibility: NotificationVisibility? = null,
)

/** PF4J extension point for catalog metadata; providers do not send notifications. */
interface NotificationCatalogProvider : ExtensionPoint {
    fun categories(): Collection<NotificationCategoryDescriptor>

    fun types(): Collection<NotificationTypeDescriptor>
}
