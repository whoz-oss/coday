package io.whozoss.agentos.notification

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.notification.catalog.CoreNotificationCatalogProvider
import io.whozoss.agentos.notification.catalog.NotificationCatalogRegistry
import io.whozoss.agentos.sdk.notification.NotificationCategoryId
import io.whozoss.agentos.sdk.notification.NotificationChannelId
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import io.whozoss.agentos.sdk.notification.catalog.NotificationCatalogProvider
import io.whozoss.agentos.sdk.notification.catalog.NotificationCategoryDescriptor
import io.whozoss.agentos.sdk.notification.catalog.NotificationDefaultPolicy
import io.whozoss.agentos.sdk.notification.catalog.NotificationTypeDescriptor
import org.pf4j.PluginManager

private class FirstProvider(
    private val categories: List<NotificationCategoryDescriptor>,
    private val types: List<NotificationTypeDescriptor>,
) : NotificationCatalogProvider {
    override fun categories() = categories

    override fun types() = types
}

private class SecondProvider(
    private val categories: List<NotificationCategoryDescriptor>,
    private val types: List<NotificationTypeDescriptor>,
) : NotificationCatalogProvider {
    override fun categories() = categories

    override fun types() = types
}

class NotificationCatalogRegistrySpec :
    StringSpec({
        val inApp = NotificationChannelId("in-app")

        fun category(id: String) =
            NotificationCategoryDescriptor(
                id = NotificationCategoryId(id),
                title = id,
                description = "d",
                defaultPolicyByChannel = mapOf(inApp to NotificationDefaultPolicy.OPT_IN),
            )

        fun type(
            id: String,
            categoryId: String,
        ) = NotificationTypeDescriptor(NotificationTypeId(id), NotificationCategoryId(categoryId), id, "d", setOf(inApp))

        fun provider(
            categories: List<NotificationCategoryDescriptor>,
            types: List<NotificationTypeDescriptor>,
        ): NotificationCatalogProvider = FirstProvider(categories, types)

        /** A provider of another class: the registry counts a provider class once, whatever the number of instances. */
        fun otherProvider(
            categories: List<NotificationCategoryDescriptor>,
            types: List<NotificationTypeDescriptor>,
        ): NotificationCatalogProvider = SecondProvider(categories, types)

        fun registry(
            spring: List<NotificationCatalogProvider>,
            plugins: List<NotificationCatalogProvider> = emptyList(),
        ): NotificationCatalogRegistry {
            val pluginManager = mockk<PluginManager>()
            every { pluginManager.getExtensions(NotificationCatalogProvider::class.java) } returns plugins
            return NotificationCatalogRegistry(spring, pluginManager)
        }

        "merges the Spring providers and the plugin extensions" {
            val registry =
                registry(
                    spring = listOf(CoreNotificationCatalogProvider()),
                    plugins = listOf(provider(listOf(category("plugin-cat")), listOf(type("plugin.type", "plugin-cat")))),
                )

            registry.initialize()

            registry.categories().map { it.id.value } shouldContainExactly listOf("shared-cases", "my-agents", "plugin-cat")
            registry.types().map { it.id.value } shouldContainExactly
                listOf(
                    "case.added",
                    "case.mention",
                    "agent.question",
                    "agent.confirmation_required",
                    "agent.finished",
                    "agent.error",
                    "plugin.type",
                )
            registry.type(NotificationIds.CASE_ADDED)?.categoryId shouldBe NotificationIds.SHARED_CASES
            registry.type(NotificationTypeId("nope")) shouldBe null
        }

        "the core catalog declares shared-cases as opt-out with in-app and e-mail for case.added" {
            val registry = registry(listOf(CoreNotificationCatalogProvider()))

            val category = registry.category(NotificationIds.SHARED_CASES)!!
            category.defaultPolicyByChannel[NotificationIds.IN_APP] shouldBe NotificationDefaultPolicy.OPT_OUT
            registry.type(NotificationIds.CASE_ADDED)!!.allowedChannels shouldBe setOf(NotificationIds.IN_APP, NotificationIds.EMAIL)
        }

        "the core catalog declares my-agents as in-app opt-out, and every migrated type in-app only" {
            val registry = registry(listOf(CoreNotificationCatalogProvider()))

            registry.category(NotificationIds.MY_AGENTS)!!.defaultPolicyByChannel shouldBe
                mapOf(NotificationIds.IN_APP to NotificationDefaultPolicy.OPT_OUT)

            val expectedCategories =
                mapOf(
                    NotificationIds.CASE_MENTION to NotificationIds.SHARED_CASES,
                    NotificationIds.AGENT_QUESTION to NotificationIds.MY_AGENTS,
                    NotificationIds.AGENT_CONFIRMATION_REQUIRED to NotificationIds.MY_AGENTS,
                    NotificationIds.AGENT_FINISHED to NotificationIds.MY_AGENTS,
                    NotificationIds.AGENT_ERROR to NotificationIds.MY_AGENTS,
                )
            expectedCategories.forEach { (typeId, categoryId) ->
                val descriptor = registry.type(typeId)!!
                descriptor.allowedChannels shouldBe setOf(NotificationIds.IN_APP)
                descriptor.categoryId shouldBe categoryId
            }
        }

        "a duplicate type id fails the startup, naming the id" {
            val registry =
                registry(
                    listOf(
                        provider(listOf(category("c")), listOf(type("dup.type", "c"))),
                        otherProvider(emptyList(), listOf(type("dup.type", "c"))),
                    ),
                )

            shouldThrow<IllegalStateException> { registry.initialize() }.message shouldContain "dup.type"
        }

        "a duplicate category id fails the startup, naming the id" {
            val registry =
                registry(listOf(provider(listOf(category("dup-cat")), emptyList()), otherProvider(listOf(category("dup-cat")), emptyList())))

            shouldThrow<IllegalStateException> { registry.initialize() }.message shouldContain "dup-cat"
        }

        "a type of an unknown category fails the startup, naming both" {
            val registry = registry(listOf(provider(emptyList(), listOf(type("orphan.type", "ghost-cat")))))

            val message = shouldThrow<IllegalStateException> { registry.initialize() }.message

            message shouldContain "orphan.type"
            message shouldContain "ghost-cat"
        }
    })
