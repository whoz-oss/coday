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
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.launch
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

/**
 * The notification routes through MVC, against the embedded Neo4j harness: a user reads and changes only their own
 * inbox and choices, the catalog shows what is registered and available, and a choice changes what a later
 * publication delivers.
 *
 * The spec runs as alice, then as bob, by switching what [UserService.getCurrentUser] answers; the users are
 * generated, so what other specs left in the shared database cannot match them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class, ExtraNotificationCatalogTestConfiguration::class)
class NotificationControllerIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var publisher: NotificationEventPublisher

    @Autowired lateinit var resolver: NotificationResolver

    @Autowired lateinit var broadcaster: NotificationBroadcaster

    @Autowired lateinit var objectMapper: ObjectMapper

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    private val alice = user("alice")
    private val bob = user("bob")
    private val caseId = UUID.randomUUID()

    private fun user(name: String) =
        User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "$name@example.com", email = "$name@example.com")

    private fun actAs(user: User) {
        every { userService.getCurrentUser() } returns user
    }

    /** Publishes a `case.added` for [recipient]; returns the id of the notification. */
    private fun publishCaseAdded(
        recipient: User,
        title: String = "Plan",
        key: String = "case.added:$caseId:${recipient.id}:${UUID.randomUUID()}",
    ): UUID =
        publisher
            .publish(
                NotificationEvent(
                    typeId = NotificationIds.CASE_ADDED,
                    recipientUserId = recipient.id,
                    entity = NotificationEntityReference("Case", caseId),
                    variables = objectMapper.createObjectNode().put("caseTitle", title).put("namespaceId", UUID.randomUUID().toString()),
                    occurredAt = Instant.now(),
                    idempotencyKey = key,
                ),
            ).notificationId

    private fun setPreference(
        typeId: String,
        channelId: String,
        enabled: Boolean?,
    ) = mockMvc.perform(
        put("/api/notifications/preferences")
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"changes":[{"typeId":"$typeId","channelId":"$channelId","enabled":${enabled ?: "null"}}]}"""),
    )

    init {
        beforeEach {
            every { userService.findByIds(any<Collection<UUID>>()) } answers {
                listOf(alice, bob).filter { it.id in firstArg<Collection<UUID>>() }
            }
            every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
            actAs(alice)
        }

        // ---------------------------------------------------------------------
        // Catalog
        // ---------------------------------------------------------------------

        "the catalog lists the shared-cases category with the in-app column only, e-mail being not registered" {
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.channels.length()""").value(1))
                .andExpect(jsonPath("""$.channels[0].id""").value("in-app"))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].policy""").value("OPT_OUT"))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels.length()""").value(1))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].enabled""").value(true))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].overridden""").value(false))
        }

        "the migrated companion events are in the catalog, on the in-app column only, and on by default" {
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.channels.length()""").value(1))
                .andExpect(jsonPath("""$.categories[?(@.id=='my-agents')].policy""").value("OPT_OUT"))
                .andExpect(jsonPath("""$.categories[?(@.id=='my-agents')].types.length()""").value(4))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.mention')].channels.length()""").value(1))

            listOf("agent.question", "agent.confirmation_required", "agent.finished", "agent.error").forEach { type ->
                mockMvc.perform(get("/api/notifications/catalog"))
                    .andExpect(jsonPath("""$.categories[?(@.id=='my-agents')].types[?(@.id=='$type')].channels.length()""").value(1))
                    .andExpect(jsonPath("""$.categories[?(@.id=='my-agents')].types[?(@.id=='$type')].channels[0].channelId""").value("in-app"))
                    .andExpect(jsonPath("""$.categories[?(@.id=='my-agents')].types[?(@.id=='$type')].channels[0].enabled""").value(true))
            }
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.mention')].channels[0].enabled""").value(true))
        }

        "a type contributed by another provider appears in the catalog with its default, with no change of the code" {
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].policy""").value("OPT_IN"))
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].subgroup""").value("Weekly"))
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].types[0].id""").value("digest.weekly"))
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].types[0].channels[0].enabled""").value(false))
        }

        // ---------------------------------------------------------------------
        // Inbox isolation
        // ---------------------------------------------------------------------

        "a user sees, counts and marks only their own notifications" {
            val bobsNotification = publishCaseAdded(bob)
            actAs(alice)
            val alicesNotification = publishCaseAdded(alice)

            mockMvc.perform(get("/api/notifications/inbox"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.items.length()""").value(1))
                .andExpect(jsonPath("""$.items[0].id""").value(alicesNotification.toString()))
                .andExpect(jsonPath("""$.unreadCount""").value(1))
            mockMvc.perform(get("/api/notifications/inbox/unread-count"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.count""").value(1))

            // Another user's id is a 404, like an unknown one, and changes nothing for them.
            mockMvc.perform(patch("/api/notifications/inbox/$bobsNotification/read")).andExpect(status().isNotFound)
            mockMvc.perform(patch("/api/notifications/inbox/${UUID.randomUUID()}/read")).andExpect(status().isNotFound)
            actAs(bob)
            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(1))
        }

        "an item carries the semantic variables and the entity, and marking it read lowers the count" {
            val id = publishCaseAdded(alice, title = "Roadmap")

            mockMvc.perform(get("/api/notifications/inbox"))
                .andExpect(jsonPath("""$.items[0].title""").value("Added to a case"))
                .andExpect(jsonPath("""$.items[0].variables.caseTitle""").value("Roadmap"))
                .andExpect(jsonPath("""$.items[0].entity.id""").value(caseId.toString()))
                .andExpect(jsonPath("""$.items[0].readAt""").doesNotExist())

            mockMvc.perform(patch("/api/notifications/inbox/$id/read")).andExpect(status().isNoContent)

            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(0))
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items[0].readAt""").exists())
        }

        // ---------------------------------------------------------------------
        // One notification, by id
        // ---------------------------------------------------------------------

        "one notification is read by id, with its variables, and the unread-count route still answers" {
            val id = publishCaseAdded(alice, title = "Roadmap")

            mockMvc.perform(get("/api/notifications/inbox/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.id""").value(id.toString()))
                .andExpect(jsonPath("""$.variables.caseTitle""").value("Roadmap"))
                .andExpect(jsonPath("""$.resolvedAt""").doesNotExist())
            // The literal route keeps precedence over the {id} pattern.
            mockMvc.perform(get("/api/notifications/inbox/unread-count"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.count""").value(1))
        }

        "a resolved notification carries resolvedAt, keeps its id, and is read" {
            val id = publishCaseAdded(alice, key = "resolvable-key")

            resolver.resolve("resolvable-key") shouldBe 1
            resolver.resolve("resolvable-key") shouldBe 0

            mockMvc.perform(get("/api/notifications/inbox/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.resolvedAt""").exists())
                .andExpect(jsonPath("""$.readAt""").exists())
            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(0))
        }

        "another user's id, an unknown id and an in-app-suppressed id are all a 404" {
            val bobs = publishCaseAdded(bob)
            setPreference("case.added", "in-app", false).andExpect(status().isOk)
            val suppressed = publishCaseAdded(alice)

            mockMvc.perform(get("/api/notifications/inbox/$bobs")).andExpect(status().isNotFound)
            mockMvc.perform(get("/api/notifications/inbox/${UUID.randomUUID()}")).andExpect(status().isNotFound)
            mockMvc.perform(get("/api/notifications/inbox/$suppressed")).andExpect(status().isNotFound)
        }

        "an item read by id whose case the user can no longer read has no entity and no variables" {
            every { permissionService.hasPermission(alice.id.toString(), any(), caseId.toString(), any()) } returns false
            val id = publishCaseAdded(alice, title = "Secret plan")

            mockMvc.perform(get("/api/notifications/inbox/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.entity""").doesNotExist())
                .andExpect(jsonPath("""$.variables.caseTitle""").doesNotExist())
        }

        "turning agent.finished off on in-app gives no inbox entry and no signal" {
            setPreference("agent.finished", "in-app", false).andExpect(status().isOk)
            val signals = mutableListOf<NotificationSignal>()
            val subscription =
                kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch(
                    start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED,
                ) { broadcaster.events().collect { signals += it } }

            publisher.publish(
                NotificationEvent(
                    typeId = NotificationIds.AGENT_FINISHED,
                    recipientUserId = alice.id,
                    entity = NotificationEntityReference("Case", caseId),
                    variables = objectMapper.createObjectNode().put("namespaceId", UUID.randomUUID().toString()),
                    occurredAt = Instant.now(),
                    idempotencyKey = "agent.finished:$caseId:${UUID.randomUUID()}",
                ),
            )
            subscription.cancel()

            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(0))
            signals.isEmpty() shouldBe true
        }

        "an item whose case the user can no longer read keeps its place but loses the entity and the variables" {
            every { permissionService.hasPermission(alice.id.toString(), any(), caseId.toString(), any()) } returns false
            publishCaseAdded(alice, title = "Secret plan")

            mockMvc.perform(get("/api/notifications/inbox"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.items.length()""").value(1))
                .andExpect(jsonPath("""$.items[0].entity""").doesNotExist())
                .andExpect(jsonPath("""$.items[0].variables.caseTitle""").doesNotExist())
        }

        "mark all read marks the user's own unread notifications, and only theirs" {
            publishCaseAdded(alice)
            publishCaseAdded(alice)
            publishCaseAdded(bob)

            mockMvc.perform(post("/api/notifications/inbox/read-all"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.updated""").value(2))

            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(0))
            actAs(bob)
            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(1))
        }

        // ---------------------------------------------------------------------
        // Deletion
        // ---------------------------------------------------------------------

        fun deleteBody(ids: List<UUID>) = """{"ids":[${ids.joinToString(",") { "\"$it\"" }}]}"""

        "deleting a notification removes it from the inbox, the unread count and the read by id" {
            val id = publishCaseAdded(alice)
            val kept = publishCaseAdded(alice)

            mockMvc.perform(
                post("/api/notifications/inbox/delete").contentType(MediaType.APPLICATION_JSON).content(deleteBody(listOf(id))),
            ).andExpect(status().isOk).andExpect(jsonPath("""$.deleted""").value(1))

            mockMvc.perform(get("/api/notifications/inbox"))
                .andExpect(jsonPath("""$.items.length()""").value(1))
                .andExpect(jsonPath("""$.items[0].id""").value(kept.toString()))
                .andExpect(jsonPath("""$.unreadCount""").value(1))
            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(1))
            mockMvc.perform(get("/api/notifications/inbox/$id")).andExpect(status().isNotFound)
        }

        "another user's id is ignored by a deletion and their notification stays intact" {
            val bobs = publishCaseAdded(bob)

            mockMvc.perform(
                post("/api/notifications/inbox/delete").contentType(MediaType.APPLICATION_JSON).content(deleteBody(listOf(bobs))),
            ).andExpect(status().isOk).andExpect(jsonPath("""$.deleted""").value(0))

            actAs(bob)
            mockMvc.perform(get("/api/notifications/inbox/$bobs")).andExpect(status().isOk)
            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(1))
        }

        "more than 100 ids in one deletion is a 400" {
            mockMvc.perform(
                post("/api/notifications/inbox/delete")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(deleteBody((1..101).map { UUID.randomUUID() })),
            ).andExpect(status().isBadRequest)
        }

        "publishing again under the key of a deleted notification creates no new inbox entry" {
            val key = "case.added:deleted-once"
            val id = publishCaseAdded(alice, key = key)
            mockMvc.perform(
                post("/api/notifications/inbox/delete").contentType(MediaType.APPLICATION_JSON).content(deleteBody(listOf(id))),
            ).andExpect(status().isOk)

            publishCaseAdded(alice, key = key)

            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(0))
            mockMvc.perform(get("/api/notifications/inbox/unread-count")).andExpect(jsonPath("""$.count""").value(0))
        }

        "the inbox page size is clamped and a negative offset is read as zero" {
            repeat(3) { publishCaseAdded(alice) }

            mockMvc.perform(get("/api/notifications/inbox?limit=2&offset=-5"))
                .andExpect(jsonPath("""$.items.length()""").value(2))
                .andExpect(jsonPath("""$.hasMore""").value(true))
            mockMvc.perform(get("/api/notifications/inbox?limit=0"))
                .andExpect(jsonPath("""$.items.length()""").value(1))
        }

        // ---------------------------------------------------------------------
        // Preferences
        // ---------------------------------------------------------------------

        "an unknown type, or a channel the type does not allow, is a 400 and nothing is written" {
            setPreference("ghost.type", "in-app", false).andExpect(status().isBadRequest)
            setPreference("case.added", "sms", false).andExpect(status().isBadRequest)
            setPreference("digest.weekly", "email", true).andExpect(status().isBadRequest)

            mockMvc.perform(get("/api/notifications/preferences"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.length()""").value(0))
        }

        "a batch with one bad pair writes none of its changes" {
            mockMvc.perform(
                put("/api/notifications/preferences")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        """{"changes":[{"typeId":"case.added","channelId":"in-app","enabled":false},
                            {"typeId":"case.added","channelId":"sms","enabled":true}]}""",
                    ),
            ).andExpect(status().isBadRequest)

            mockMvc.perform(get("/api/notifications/preferences")).andExpect(jsonPath("""$.length()""").value(0))
        }

        "turning case.added off hides the next notification, turning it back on restores delivery" {
            setPreference("case.added", "in-app", false)
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].enabled""").value(false))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].overridden""").value(true))

            publishCaseAdded(alice)
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(0))
            mockMvc.perform(get("/api/notifications/preferences"))
                .andExpect(jsonPath("""$.length()""").value(1))
                .andExpect(jsonPath("""$[0].enabled""").value(false))

            setPreference("case.added", "in-app", null)
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].overridden""").value(false))
            publishCaseAdded(alice)

            // Only the event published after turning it back on: the suppressed one is not replayed.
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(1))
        }

        "the choices of a user do not change what another receives" {
            setPreference("case.added", "in-app", false).andExpect(status().isOk)
            actAs(bob)

            publishCaseAdded(bob)

            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(1))
            mockMvc.perform(get("/api/notifications/preferences")).andExpect(jsonPath("""$.length()""").value(0))
        }

        "turning an opt-in type on from its default makes it effective, and the catalog says it was overridden" {
            setPreference("digest.weekly", "in-app", true)
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].types[0].channels[0].enabled""").value(true))
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].types[0].channels[0].defaultEnabled""").value(false))
                .andExpect(jsonPath("""$.categories[?(@.id=='digests')].types[0].channels[0].overridden""").value(true))
        }
    }
}
