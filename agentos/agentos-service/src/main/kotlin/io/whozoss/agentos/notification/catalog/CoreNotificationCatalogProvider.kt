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
            NotificationCategoryDescriptor(
                id = NotificationIds.MY_AGENTS,
                title = "My agents",
                description = "Runs you started.",
                defaultPolicyByChannel = mapOf(NotificationIds.IN_APP to NotificationDefaultPolicy.OPT_OUT),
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
            NotificationTypeDescriptor(
                id = NotificationIds.CASE_MENTION,
                categoryId = NotificationIds.SHARED_CASES,
                title = "Mentioned in a case",
                description = "A teammate mentioned you with @ in a shared case.",
                allowedChannels = setOf(NotificationIds.IN_APP),
            ),
            NotificationTypeDescriptor(
                id = NotificationIds.AGENT_QUESTION,
                categoryId = NotificationIds.MY_AGENTS,
                title = "An agent asks you a question",
                description = "An agent you started needs your answer.",
                allowedChannels = setOf(NotificationIds.IN_APP),
            ),
            NotificationTypeDescriptor(
                id = NotificationIds.AGENT_CONFIRMATION_REQUIRED,
                categoryId = NotificationIds.MY_AGENTS,
                title = "An agent needs your confirmation",
                description = "An agent you started waits for you to approve an action.",
                allowedChannels = setOf(NotificationIds.IN_APP),
            ),
            NotificationTypeDescriptor(
                id = NotificationIds.AGENT_FINISHED,
                categoryId = NotificationIds.MY_AGENTS,
                title = "Agent finished",
                description = "An agent you started finished its work.",
                allowedChannels = setOf(NotificationIds.IN_APP),
            ),
            NotificationTypeDescriptor(
                id = NotificationIds.AGENT_ERROR,
                categoryId = NotificationIds.MY_AGENTS,
                title = "Agent error",
                description = "A run you started stopped on an error.",
                allowedChannels = setOf(NotificationIds.IN_APP),
            ),
        )
}
