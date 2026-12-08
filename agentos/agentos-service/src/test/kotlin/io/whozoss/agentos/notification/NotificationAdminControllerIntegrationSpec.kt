package io.whozoss.agentos.notification

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.whozoss.agentos.notification.admin.NotificationSettingRepository
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.neo4j.driver.Driver
import org.slf4j.LoggerFactory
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
 * The administration routes of notifications through MVC, against the embedded Neo4j harness: access control, the
 * default view, the validation of a channel configuration, secrets, and the effect of what an administrator decides
 * on the catalog and the inbox of users.
 *
 * The settings are instance-wide and the database is shared by the other specs: every test starts from, and the spec
 * leaves, a database with no notification setting.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class, SecretTestChannelConfiguration::class)
class NotificationAdminControllerIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var publisher: NotificationEventPublisher

    @Autowired lateinit var objectMapper: ObjectMapper

    @Autowired lateinit var settings: NotificationSettingRepository

    @Autowired lateinit var driver: Driver

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    private val admin = user("root", isAdmin = true)
    private var alice = user("alice")
    private var bob = user("bob")
    private val caseId = UUID.randomUUID()

    private fun user(
        name: String,
        isAdmin: Boolean = false,
    ) = User(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        externalId = "$name@example.com",
        email = "$name@example.com",
        isAdmin = isAdmin,
    )

    private fun actAs(user: User) {
        every { userService.getCurrentUser() } returns user
    }

    private fun putJson(
        url: String,
        body: String,
    ) = mockMvc.perform(put(url).contentType(MediaType.APPLICATION_JSON).content(body))

    private fun putChannel(
        channelId: String,
        body: String,
    ) = putJson("/api/admin/notifications/channels/$channelId", body)

    private fun putType(
        typeId: String,
        body: String,
    ) = putJson("/api/admin/notifications/types/$typeId", body)

    private fun setPreference(
        typeId: String,
        channelId: String,
        enabled: Boolean?,
    ) = putJson(
        "/api/notifications/preferences",
        """{"changes":[{"typeId":"$typeId","channelId":"$channelId","enabled":${enabled ?: "null"}}]}""",
    )

    private fun publishCaseAdded(recipient: User): UUID =
        publisher
            .publish(
                NotificationEvent(
                    typeId = NotificationIds.CASE_ADDED,
                    recipientUserId = recipient.id,
                    entity = NotificationEntityReference("Case", caseId),
                    variables = objectMapper.createObjectNode().put("caseTitle", "Plan"),
                    occurredAt = Instant.now(),
                    idempotencyKey = "case.added:$caseId:${recipient.id}:${UUID.randomUUID()}",
                ),
            ).notificationId

    private fun clearSettings() {
        driver.session().use { session ->
            session.run("MATCH (s:NotificationChannelSetting) DETACH DELETE s").consume()
            session.run("MATCH (s:NotificationTypeSetting) DETACH DELETE s").consume()
        }
    }

    init {
        beforeEach {
            clearSettings()
            // Fresh users for every test: the inboxes live in a database shared with the other specs.
            alice = user("alice")
            bob = user("bob")
            every { userService.findByIds(any<Collection<UUID>>()) } answers {
                listOf(alice, bob, admin).filter { it.id in firstArg<Collection<UUID>>() }
            }
            every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
            actAs(admin)
        }
        afterSpec { clearSettings() }

        // ---------------------------------------------------------------------
        // Access control
        // ---------------------------------------------------------------------

        "a user who is not an administrator gets 403 on every route, and nothing is written" {
            actAs(alice)

            mockMvc.perform(get("/api/admin/notifications/configuration")).andExpect(status().isForbidden)
            putChannel("in-app", """{"enabled":false}""").andExpect(status().isForbidden)
            putType("case.added", """{"enabled":false}""").andExpect(status().isForbidden)

            settings.findChannelSettings().shouldBeEmpty()
            settings.findTypeSettings().shouldBeEmpty()
        }

        // ---------------------------------------------------------------------
        // The view of a new instance
        // ---------------------------------------------------------------------

        "a new instance has every channel enabled, the in-app one available, and every type enabled with its catalog defaults" {
            mockMvc.perform(get("/api/admin/notifications/configuration"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.channels[?(@.id=='in-app')].enabled""").value(true))
                .andExpect(jsonPath("""$.channels[?(@.id=='in-app')].status""").value("AVAILABLE"))
                .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].enabled""").value(true))
                .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].status""").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].secrets[0].field""").value("token"))
                .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].secrets[0].configured""").value(false))
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].enabled""").value(true))
                .andExpect(
                    jsonPath(
                        """$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[?(@.channelId=='in-app')].effectiveDefault""",
                    ).value(true),
                ).andExpect(
                    jsonPath(
                        """$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[?(@.channelId=='email')].registered""",
                    ).value(false),
                )
        }

        // ---------------------------------------------------------------------
        // Channel configuration and secrets
        // ---------------------------------------------------------------------

        "an invalid configuration is a 400 with one error per field, none echoing the value, and nothing is written" {
            val tooLong = "h".repeat(60)

            val response =
                putChannel("secret-test", """{"configuration":{"port":"abc","foo":"bar","host":"$tooLong"}}""")
                    .andExpect(status().isBadRequest)
                    .andExpect(jsonPath("""$.fieldErrors.length()""").value(3))
                    .andExpect(jsonPath("""$.fieldErrors[?(@.field=='port')].code""").value("INVALID_TYPE"))
                    .andExpect(jsonPath("""$.fieldErrors[?(@.field=='foo')].code""").value("UNKNOWN_FIELD"))
                    .andExpect(jsonPath("""$.fieldErrors[?(@.field=='host')].code""").value("TOO_LONG"))
                    .andReturn()
                    .response.contentAsString

            response shouldNotContain "abc"
            response shouldNotContain tooLong
            settings.findChannelSettings().shouldBeEmpty()
        }

        "a valid configuration with the secret makes the channel available, and the secret is only reported as configured" {
            val response =
                putChannel("secret-test", """{"configuration":{"host":"smtp.example.com","port":25,"token":"s3cr3t-value"}}""")
                    .andExpect(status().isOk)
                    .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].status""").value("AVAILABLE"))
                    .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].values.host""").value("smtp.example.com"))
                    .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].secrets[0].configured""").value(true))
                    .andReturn()
                    .response.contentAsString

            response shouldNotContain "s3cr3t-value"
            settings.findChannelSettings().single().configuration.get("token").asText() shouldBe "s3cr3t-value"
        }

        "a save without the secret, or with an empty one, keeps the stored secret" {
            putChannel("secret-test", """{"configuration":{"host":"a.example.com","token":"keep-me"}}""").andExpect(status().isOk)

            putChannel("secret-test", """{"configuration":{"host":"b.example.com"}}""").andExpect(status().isOk)
            putChannel("secret-test", """{"configuration":{"host":"c.example.com","token":""}}""")
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].secrets[0].configured""").value(true))

            val stored = settings.findChannelSettings().single().configuration
            stored.get("token").asText() shouldBe "keep-me"
            stored.get("host").asText() shouldBe "c.example.com"
        }

        "clearing a secret is explicit, and makes the channel not configured" {
            putChannel("secret-test", """{"configuration":{"host":"a.example.com","token":"t"}}""").andExpect(status().isOk)

            putChannel("secret-test", """{"clearSecrets":["token"]}""")
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].status""").value("NOT_CONFIGURED"))
                .andExpect(jsonPath("""$.channels[?(@.id=='secret-test')].secrets[0].configured""").value(false))
            settings.findChannelSettings().single().configuration.has("token") shouldBe false
            settings.findChannelSettings().single().configuration.get("host").asText() shouldBe "a.example.com"
        }

        "clearing a field that is not a secret is a NOT_A_SECRET error" {
            putChannel("secret-test", """{"clearSecrets":["host"]}""")
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("""$.fieldErrors[0].code""").value("NOT_A_SECRET"))
                .andExpect(jsonPath("""$.fieldErrors[0].field""").value("host"))
        }

        "a configuration for a channel with nothing to configure is refused, an unknown channel is a 404" {
            putChannel("in-app", """{"configuration":{"x":"y"}}""").andExpect(status().isBadRequest)
            putChannel("ghost", """{"enabled":false}""").andExpect(status().isNotFound)
            settings.findChannelSettings().shouldBeEmpty()
        }

        // ---------------------------------------------------------------------
        // What the administrator's choices do to users
        // ---------------------------------------------------------------------

        "a disabled type creates no inbox entry and leaves the catalog, an entry sent before stays readable, and enabling brings back the choice" {
            actAs(alice)
            val before = publishCaseAdded(alice)
            setPreference("case.added", "in-app", false).andExpect(status().isOk)

            actAs(admin)
            putType("case.added", """{"enabled":false}""")
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].enabled""").value(false))

            actAs(bob)
            publishCaseAdded(bob)
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(0))
            actAs(alice)
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(status().isOk)
                // case.mention stays enabled: the category remains, without the type the administrator turned off.
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')]""").isEmpty)
                .andExpect(jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.mention')].id""").value("case.mention"))
            mockMvc.perform(get("/api/notifications/inbox"))
                .andExpect(jsonPath("""$.items.length()""").value(1))
                .andExpect(jsonPath("""$.items[0].id""").value(before.toString()))

            actAs(admin)
            putType("case.added", """{"enabled":true}""").andExpect(status().isOk)
            actAs(alice)
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(
                    jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].overridden""").value(true),
                ).andExpect(
                    jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].enabled""").value(false),
                )
        }

        "an agent type an administrator turned off reaches nobody, and leaves the preferences" {
            putType("agent.question", """{"enabled":false}""").andExpect(status().isOk)

            listOf(alice, bob).forEach { recipient ->
                actAs(recipient)
                publisher.publish(
                    NotificationEvent(
                        typeId = NotificationIds.AGENT_QUESTION,
                        recipientUserId = recipient.id,
                        entity = NotificationEntityReference("Case", caseId),
                        variables = objectMapper.createObjectNode().put("namespaceId", UUID.randomUUID().toString()),
                        occurredAt = Instant.now(),
                        idempotencyKey = "agent.question:${UUID.randomUUID()}",
                    ),
                )
                mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(0))
                mockMvc.perform(get("/api/notifications/catalog"))
                    .andExpect(jsonPath("""$.categories[?(@.id=='my-agents')].types[?(@.id=='agent.question')]""").isEmpty)
            }
        }

        "a disabled in-app channel creates no inbox entry and its column leaves the catalog" {
            putChannel("in-app", """{"enabled":false}""")
                .andExpect(status().isOk)
                .andExpect(jsonPath("""$.channels[?(@.id=='in-app')].status""").value("DISABLED"))

            actAs(alice)
            publishCaseAdded(alice)
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(0))
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(jsonPath("""$.channels.length()""").value(0))
                .andExpect(jsonPath("""$.categories.length()""").value(0))

            actAs(admin)
            putChannel("in-app", """{"enabled":true}""").andExpect(status().isOk)
            actAs(alice)
            publishCaseAdded(alice)
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(1))
        }

        "an instance default changes the effective value for a user with no choice, not for one with a choice" {
            actAs(bob)
            setPreference("case.added", "in-app", true).andExpect(status().isOk)
            actAs(admin)

            putType("case.added", """{"defaults":[{"channelId":"in-app","enabled":false}]}""")
                .andExpect(status().isOk)
                .andExpect(
                    jsonPath(
                        """$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[?(@.channelId=='in-app')].instanceDefault""",
                    ).value(false),
                ).andExpect(
                    jsonPath(
                        """$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[?(@.channelId=='in-app')].effectiveDefault""",
                    ).value(false),
                )

            actAs(alice)
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(
                    jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].enabled""").value(false),
                ).andExpect(
                    jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].defaultEnabled""").value(false),
                )
            publishCaseAdded(alice)
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(0))
            actAs(bob)
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(
                    jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].enabled""").value(true),
                )
            publishCaseAdded(bob)
            mockMvc.perform(get("/api/notifications/inbox")).andExpect(jsonPath("""$.items.length()""").value(1))

            actAs(admin)
            putType("case.added", """{"defaults":[{"channelId":"in-app","enabled":null}]}""").andExpect(status().isOk)
            actAs(alice)
            mockMvc.perform(get("/api/notifications/catalog"))
                .andExpect(
                    jsonPath("""$.categories[?(@.id=='shared-cases')].types[?(@.id=='case.added')].channels[0].enabled""").value(true),
                )
        }

        "a default for a channel the type does not allow or that is not registered is a 400, an unknown type a 404" {
            putType("case.added", """{"defaults":[{"channelId":"sms","enabled":true}]}""").andExpect(status().isBadRequest)
            putType("case.added", """{"defaults":[{"channelId":"email","enabled":true}]}""").andExpect(status().isBadRequest)
            putType("ghost.type", """{"enabled":false}""").andExpect(status().isNotFound)
            settings.findTypeSettings().shouldBeEmpty()
        }

        "a user cannot store a choice for a disabled type or an unavailable channel, and nothing is written" {
            putType("case.added", """{"enabled":false}""").andExpect(status().isOk)
            actAs(alice)
            setPreference("case.added", "in-app", false).andExpect(status().isBadRequest)

            actAs(admin)
            putType("case.added", """{"enabled":true}""").andExpect(status().isOk)
            putChannel("in-app", """{"enabled":false}""").andExpect(status().isOk)
            actAs(alice)
            setPreference("case.added", "in-app", false).andExpect(status().isBadRequest)

            mockMvc.perform(get("/api/notifications/preferences")).andExpect(jsonPath("""$.length()""").value(0))
        }

        // ---------------------------------------------------------------------
        // Audit
        // ---------------------------------------------------------------------

        "a change is audited with who (by id), which channel and which fields, and no value" {
            val logger = LoggerFactory.getLogger("io.whozoss.agentos.notification.admin.NotificationAdminService") as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            try {
                putChannel("secret-test", """{"enabled":true,"configuration":{"host":"audit.example.com","token":"audit-secret-value"}}""")
                    .andExpect(status().isOk)
                putType("case.added", """{"enabled":false}""").andExpect(status().isOk)
            } finally {
                logger.detachAppender(appender)
            }

            val lines = appender.list.map { it.formattedMessage }
            lines shouldHaveSize 2
            lines[0] shouldContain admin.id.toString()
            lines[0] shouldContain "secret-test"
            lines[0] shouldContain "host"
            lines[0] shouldContain "token (secret)"
            lines.forEach {
                it shouldNotContain admin.externalId
                it shouldNotContain "audit-secret-value"
                it shouldNotContain "audit.example.com"
            }
            lines[1] shouldContain "case.added"
            lines[1] shouldContain "enabled true->false"
        }
    }
}
