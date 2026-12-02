package io.whozoss.agentos.notification

import io.whozoss.agentos.sdk.notification.NotificationCategoryId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCatalogProvider
import io.whozoss.agentos.sdk.notification.catalog.NotificationCategoryDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationDefaultPolicy
import io.whozoss.agentos.sdk.notification.catalog.NotificationTypeDescriptor
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean

/**
 * Adds a type that the code of the service knows nothing about, as a plugin would: an opt-in category with one
 * type on the inbox. The specs that import it show that the catalog, the preferences and the inbox need no
 * change nor migration for it.
 */
@TestConfiguration
class ExtraNotificationCatalogTestConfiguration {
    @Bean
    fun extraNotificationCatalogProvider(): NotificationCatalogProvider = ExtraNotificationCatalogProvider()

    companion object {
        val DIGEST_CATEGORY = NotificationCategoryId("digests")
        val DIGEST_TYPE = NotificationTypeId("digest.weekly")
    }
}

class ExtraNotificationCatalogProvider : NotificationCatalogProvider {
    override fun categories() =
        listOf(
            NotificationCategoryDescriptor(
                id = ExtraNotificationCatalogTestConfiguration.DIGEST_CATEGORY,
                title = "Digests",
                description = "Summaries sent now and then.",
                defaultPolicyByChannel = mapOf(NotificationIds.IN_APP to NotificationDefaultPolicy.OPT_IN),
                subgroup = "Weekly",
            ),
        )

    override fun types() =
        listOf(
            NotificationTypeDescriptor(
                id = ExtraNotificationCatalogTestConfiguration.DIGEST_TYPE,
                categoryId = ExtraNotificationCatalogTestConfiguration.DIGEST_CATEGORY,
                title = "Weekly digest",
                description = "What happened this week.",
                allowedChannels = setOf(NotificationIds.IN_APP),
            ),
        )
}
