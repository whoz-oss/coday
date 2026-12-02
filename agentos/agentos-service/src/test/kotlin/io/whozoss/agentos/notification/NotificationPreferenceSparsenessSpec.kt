package io.whozoss.agentos.notification

import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

/**
 * Guard of the sparseness of the preferences: the store holds only what a user explicitly chose.
 *
 * Reading the catalog, publishing, and returning a choice to its default leave no `NotificationPreference` node
 * behind, and a type added to the catalog (here by [ExtraNotificationCatalogTestConfiguration], as a plugin would)
 * is effective with its default straight away, with no node and no migration. A change that wrote a row per
 * (user, type, channel) when a user is created, or when the catalog is read, fails here.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class, ExtraNotificationCatalogTestConfiguration::class)
class NotificationPreferenceSparsenessSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var publisher: NotificationEventPublisher

    @Autowired lateinit var objectMapper: ObjectMapper

    @Autowired lateinit var driver: Driver

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    private fun freshUser() =
        User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "u-${UUID.randomUUID()}", email = "u@example.com")
            .also { user ->
                every { userService.getCurrentUser() } returns user
                every { userService.findByIds(any<Collection<UUID>>()) } answers {
                    listOf(user).filter { it.id in firstArg<Collection<UUID>>() }
                }
            }

    /** The preference nodes stored for [user]: the thing the guard is about. */
    private fun storedPreferences(user: User): Long =
        driver.session().use { session ->
            session
                .run(
                    "MATCH (p:NotificationPreference {userId: \$userId}) RETURN count(p) AS n",
                    mapOf("userId" to user.id.toString()),
                ).single()["n"]
                .asLong()
        }

    private fun publish(
        user: User,
        typeId: io.whozoss.agentos.sdk.notification.NotificationTypeId = NotificationIds.CASE_ADDED,
    ) = publisher.publish(
        NotificationEvent(
            typeId = typeId,
            recipientUserId = user.id,
            variables = objectMapper.createObjectNode(),
            occurredAt = Instant.now(),
            idempotencyKey = "k-${UUID.randomUUID()}",
        ),
    )

    init {
        beforeEach { every { permissionService.hasPermission(any(), any(), any(), any()) } returns true }

        "reading the catalog and publishing for a fresh user store no preference" {
            val user = freshUser()

            mockMvc.perform(get("/api/notifications/catalog")).andExpect(status().isOk)
            mockMvc.perform(get("/api/notifications/preferences")).andExpect(status().isOk)
            publish(user)
            publish(user, ExtraNotificationCatalogTestConfiguration.DIGEST_TYPE)

            storedPreferences(user) shouldBe 0
        }

        "setting a choice then returning it to the default leaves no preference stored" {
            val user = freshUser()

            mockMvc.perform(
                put("/api/notifications/preferences")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"changes":[{"typeId":"case.added","channelId":"in-app","enabled":false}]}"""),
            ).andExpect(status().isOk)
            storedPreferences(user) shouldBe 1

            mockMvc.perform(
                put("/api/notifications/preferences")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"changes":[{"typeId":"case.added","channelId":"in-app","enabled":null}]}"""),
            ).andExpect(status().isOk)
            storedPreferences(user) shouldBe 0
        }

        "a choice made twice for the same pair is one node, not two" {
            val user = freshUser()
            val body = """{"changes":[{"typeId":"case.added","channelId":"in-app","enabled":false}]}"""

            repeat(2) {
                mockMvc.perform(put("/api/notifications/preferences").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk)
            }

            storedPreferences(user) shouldBe 1
        }

        "a type added to the catalog is effective with its default, with no node and no migration" {
            val user = freshUser()

            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].types[0].channels[0].enabled""").value(false))
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].types[0].channels[0].overridden""").value(false))
            publish(user, ExtraNotificationCatalogTestConfiguration.DIGEST_TYPE)

            // Opt-in and never turned on: not delivered, and still nothing stored.
            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(0))
            storedPreferences(user) shouldBe 0
        }
    }
}
