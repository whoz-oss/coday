package io.whozoss.agentos.notification.catalog

import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.sdk.notification.catalog.NotificationCatalogProvider
import io.whozoss.agentos.sdk.notification.catalog.NotificationCategoryDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationDefaultPolicy
import io.whozoss.agentos.sdk.notification.catalog.NotificationTypeDescriptor
import org.springframework.stereotype.Component

/** The notification types the service itself produces. Plugins contribute theirs through their own provider. */
@Component
class CoreNotificationCatalogProvider : NotificationCatalogProvider {
    override fun categories(): Collection<NotificationCategoryDescriptor> =
        listOf(
            NotificationCategoryDescriptor(
                id = NotificationIds.SHARED_CASES,
                title = "Shared cases",
                description = "Cases other people share with you.",
                defaultPolicyByChannel =
                    mapOf(
                        NotificationIds.IN_APP to NotificationDefaultPolicy.OPT_OUT,
                        NotificationIds.EMAIL to NotificationDefaultPolicy.OPT_OUT,
                    ),
            ),
        )

    override fun types(): Collection<NotificationTypeDescriptor> =
        listOf(
            NotificationTypeDescriptor(
                id = NotificationIds.CASE_ADDED,
                categoryId = NotificationIds.SHARED_CASES,
                title = "Added to a case",
                description = "Someone added you to a case.",
                allowedChannels = setOf(NotificationIds.IN_APP, NotificationIds.EMAIL),
            ),
        )
}
