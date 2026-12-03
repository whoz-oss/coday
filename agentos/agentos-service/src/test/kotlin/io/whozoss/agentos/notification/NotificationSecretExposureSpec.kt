package io.whozoss.agentos.notification

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.fasterxml.jackson.databind.ObjectMapper
import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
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
import java.time.Instant
import java.util.UUID

/**
 * Guard of the invariant of the administration lot: a secret of a channel configuration is never in a response, an
 * error included, and never in a log line.
 *
 * An administrator stores a token, then every route of the subsystem that could carry it is called (the valid save,
 * an invalid save that carries the token again, both reads of the administration view, a type update, the catalog and
 * the preferences of a user, a publication that reaches the channel), and the bodies and every log event of the run
 * are searched for the token. A change that echoed the configuration in a DTO, in a field error or in a log message
 * fails here.
 *
 * It has its own test configuration, independent of the other specs.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class, SecretTestChannelConfiguration::class)
class NotificationSecretExposureSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var publisher: NotificationEventPublisher

    @Autowired lateinit var driver: Driver

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    private val admin =
        User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "root@example.com", email = "root@example.com", isAdmin = true)
    private val alice =
        User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice@example.com", email = "alice@example.com")

    private fun clearSettings() {
        driver.session().use { session ->
            session.run("MATCH (s:NotificationChannelSetting) DETACH DELETE s").consume()
            session.run("MATCH (s:NotificationTypeSetting) DETACH DELETE s").consume()
        }
    }

    init {
        afterSpec { clearSettings() }

        "the token of a channel is in no response and no log line of the subsystem" {
            clearSettings()
            val token = "guard-secret-1885-${UUID.randomUUID()}"
            every { permissionService.hasPermission(any(), any(), any(), any()) } returns true
            every { userService.findByIds(any<Collection<UUID>>()) } answers {
                listOf(alice, admin).filter { it.id in firstArg<Collection<UUID>>() }
            }
            val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            root.addAppender(appender)
            val bodies = mutableListOf<String>()

            fun record(result: org.springframework.test.web.servlet.ResultActions) {
                bodies += result.andReturn().response.contentAsString
            }

            try {
                every { userService.getCurrentUser() } returns admin
                // The valid save, which carries the token.
                record(
                    mockMvc.perform(
                        put("/api/admin/notifications/channels/secret-test")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"configuration":{"host":"smtp.example.com","token":"$token"}}"""),
                    ),
                )
                // An invalid save that carries the token again: the errors must not echo it.
                record(
                    mockMvc.perform(
                        put("/api/admin/notifications/channels/secret-test")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"configuration":{"host":"smtp.example.com","port":"$token","token":"$token"}}"""),
                    ),
                )
                record(mockMvc.perform(get("/api/admin/notifications/configuration")))
                record(
                    mockMvc.perform(
                        put("/api/admin/notifications/types/case.added")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"defaults":[{"channelId":"in-app","enabled":true}]}"""),
                    ),
                )
                record(
                    mockMvc.perform(
                        put("/api/admin/notifications/channels/secret-test")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"clearSecrets":["host"],"configuration":{"host":"$token-$token-$token-$token-$token-$token"}}"""),
                    ),
                )

                every { userService.getCurrentUser() } returns alice
                record(mockMvc.perform(get("/api/notifications/catalog")))
                record(mockMvc.perform(get("/api/notifications/preferences")))
                record(
                    mockMvc.perform(
                        put("/api/notifications/preferences")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"changes":[{"typeId":"case.added","channelId":"in-app","enabled":false}]}"""),
                    ),
                )
                publisher.publish(
                    NotificationEvent(
                        typeId = NotificationIds.CASE_ADDED,
                        recipientUserId = alice.id,
                        variables = ObjectMapper().createObjectNode(),
                        occurredAt = Instant.now(),
                        idempotencyKey = "guard-${UUID.randomUUID()}",
                    ),
                )

                // Non-admin routes answered 403 still carry no secret.
                record(mockMvc.perform(get("/api/admin/notifications/configuration")))
            } finally {
                root.detachAppender(appender)
            }

            (bodies.size >= 9) shouldBe true
            bodies.forEach { it shouldNotContain token }
            appender.list.forEach {
                it.formattedMessage shouldNotContain token
                it.throwableProxy?.message?.let { message -> message shouldNotContain token }
            }
        }
    }
}
