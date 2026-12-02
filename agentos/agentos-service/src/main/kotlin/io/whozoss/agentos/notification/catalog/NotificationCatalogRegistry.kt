package io.whozoss.agentos.notification.catalog

import io.whozoss.agentos.sdk.notification.NotificationCategoryId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCatalogProvider
import io.whozoss.agentos.sdk.notification.catalog.NotificationCategoryDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationTypeDescriptor
import jakarta.annotation.PostConstruct
import mu.KLogging
import org.pf4j.PluginManager
import org.springframework.stereotype.Component

/**
 * The notification catalog: every category and type contributed by Spring beans of the service and by PF4J
 * extensions, merged once at startup.
 *
 * A duplicate category or type id, or a type whose category nobody declares, fails the startup with a message naming
 * the id and the providers involved: a silent replacement would change what users are asked, or what they receive.
 *
 * The same provider class seen both as a Spring bean and as a PF4J extension (pf4j-spring registers extensions as
 * beans) counts once.
 */
@Component
class NotificationCatalogRegistry(
    private val springProviders: List<NotificationCatalogProvider> = emptyList(),
    private val pluginManager: PluginManager,
) {
    private val merged: MergedCatalog by lazy { merge() }

    /** Builds the catalog now, so that an invalid one stops the startup. */
    @PostConstruct
    fun initialize() {
        val catalog = merged
        logger.info { "[NotificationCatalog] ${catalog.categories.size} category(ies), ${catalog.types.size} type(s)" }
    }

    fun categories(): List<NotificationCategoryDescriptor> = merged.categories.values.map { it.descriptor }

    fun types(): List<NotificationTypeDescriptor> = merged.types.values.map { it.descriptor }

    fun category(id: NotificationCategoryId): NotificationCategoryDescriptor? = merged.categories[id]?.descriptor

    fun type(id: NotificationTypeId): NotificationTypeDescriptor? = merged.types[id]?.descriptor

    private fun merge(): MergedCatalog {
        val categories = LinkedHashMap<NotificationCategoryId, Owned<NotificationCategoryDescriptor>>()
        val types = LinkedHashMap<NotificationTypeId, Owned<NotificationTypeDescriptor>>()
        providers().forEach { provider ->
            val owner = provider::class.java.name
            provider.categories().forEach { category ->
                categories.put(category.id, Owned(category, owner))?.let { previous ->
                    error(
                        "Duplicate notification category '${category.id.value}' declared by ${previous.owner} and $owner",
                    )
                }
            }
            provider.types().forEach { type ->
                types.put(type.id, Owned(type, owner))?.let { previous ->
                    error("Duplicate notification type '${type.id.value}' declared by ${previous.owner} and $owner")
                }
            }
        }
        types.values.forEach { type ->
            check(type.descriptor.categoryId in categories) {
                "Notification type '${type.descriptor.id.value}' declared by ${type.owner} belongs to the unknown " +
                    "category '${type.descriptor.categoryId.value}'"
            }
        }
        return MergedCatalog(categories, types)
    }

    private fun providers(): List<NotificationCatalogProvider> =
        (springProviders + pluginManager.getExtensions(NotificationCatalogProvider::class.java))
            .distinctBy { it::class.java.name }

    private data class Owned<T>(
        val descriptor: T,
        val owner: String,
    )

    private class MergedCatalog(
        val categories: Map<NotificationCategoryId, Owned<NotificationCategoryDescriptor>>,
        val types: Map<NotificationTypeId, Owned<NotificationTypeDescriptor>>,
    )

    companion object : KLogging()
}
