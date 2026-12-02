package io.whozoss.agentos.lumisdata

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSupport
import io.whozoss.agentos.user.UserRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant

/**
 * The endpoint of the Lumisdata bridge through the whole web stack: the security chain, the authentication filter, the
 * controller. The processor is a mock, so what is asserted is what the endpoint decides before any case exists:
 * who is let in, what is acknowledged with which status, and what reaches the processor.
 *
 * The bridge is switched on for this context only, with test credentials that are not secrets.
 *
 * **No user is created by a request to the bridge** (AC-sec1): the application resolves, and auto-creates, the user of
 * every other request, in local mode from the OS user and in auth mode from `X-External-User-Id`. The specs count the
 * users in the database around a bridge request, and prove the count can move with a control request to another
 * endpoint, so that "no user" is not the vacuous result of a counter that never changes.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = [
        "agentos.lumisdata.enabled=true",
        "agentos.lumisdata.inbound-token=test-inbound-token",
        "agentos.lumisdata.signing-secret=test-signing-secret-0123456789abcdef",
        "agentos.lumisdata.answer-url=http://localhost:9/product/answers",
        "agentos.lumisdata.namespace-id=10000000-0000-0000-0000-000000000001",
        "agentos.lumisdata.agent-name=Astra",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class LumisdataControllerMvcIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var driver: Driver

    @MockkBean lateinit var processor: LumisdataEventProcessor

    private val token = "test-inbound-token"
    private val secret = "test-signing-secret-0123456789abcdef"

    private fun message(
        eventId: String = "event-1",
        type: String = "MESSAGE",
        extra: String = "",
    ) = """{"eventId":"$eventId","type":"$type","identity":{"channel":"SLACK","channelUserId":"U1","email":"jane@acme.com"},"input":{"type":"TEXT","messageId":"m1","text":"What are my missions?"}$extra}"""

    private fun now(): String = Instant.now().epochSecond.toString()

    /** A request exactly as the bridge sends it, each part overridable to break it. */
    private fun send(
        body: String,
        authorization: String? = "Bearer $token",
        timestamp: String? = now(),
        signatureSecret: String = secret,
        signature: String? = LumisdataSignature.sign(signatureSecret, timestamp ?: "0", body.toByteArray(Charsets.UTF_8)),
        extraHeaders: Map<String, String> = emptyMap(),
    ) = mockMvc.perform(
        post(LumisdataPaths.EVENTS_PATH)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body.toByteArray(Charsets.UTF_8))
            .apply {
                authorization?.let { header("Authorization", it) }
                timestamp?.let { header(LumisdataSignature.TIMESTAMP_HEADER, it) }
                signature?.let { header(LumisdataSignature.SIGNATURE_HEADER, it) }
                extraHeaders.forEach { (name, value) -> header(name, value) }
            },
    )

    init {
        beforeEach {
            Neo4jContainerSupport.clearDatabase(driver)
            clearMocks(processor)
            every { processor.accept(any()) } returns true
        }

        // -------------------------------------------------------------------------
        // AC9: unauthenticated
        // -------------------------------------------------------------------------

        "a request without any authentication is refused with 401 and reaches nobody" {
            val body = message()

            send(body, authorization = null, timestamp = null, signature = null).andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a wrong bearer token is refused with 401, even with a valid signature" {
            send(message(), authorization = "Bearer not-the-token").andExpect(status().isUnauthorized)
            send(message(), authorization = "Basic $token").andExpect(status().isUnauthorized)
            send(message(), authorization = token).andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a missing token is refused with 401, even with a valid signature" {
            send(message(), authorization = null).andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a bad signature is refused with 401, even with the right token" {
            send(message(), signatureSecret = "another-secret").andExpect(status().isUnauthorized)
            send(message(), signature = "v0=" + "0".repeat(64)).andExpect(status().isUnauthorized)
            send(message(), signature = null).andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a body altered after it was signed is refused with 401" {
            val timestamp = now()
            val signed = message(eventId = "signed")
            val signature = LumisdataSignature.sign(secret, timestamp, signed.toByteArray(Charsets.UTF_8))

            send(message(eventId = "altered"), timestamp = timestamp, signature = signature).andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a stale or future timestamp is refused with 401, even when it is signed" {
            listOf(Instant.now().epochSecond - 301, Instant.now().epochSecond + 301).forEach { epoch ->
                send(message(), timestamp = epoch.toString()).andExpect(status().isUnauthorized)
            }
            send(message(), timestamp = "yesterday").andExpect(status().isUnauthorized)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a request that is refused says nothing: an empty body" {
            val body = send(message(), authorization = "Bearer nope").andReturn().response.contentAsString

            body shouldBe ""
        }

        "an empty request is refused with 401, not an error" {
            mockMvc.perform(post(LumisdataPaths.EVENTS_PATH)).andExpect(status().isUnauthorized)
        }

        // -------------------------------------------------------------------------
        // Acknowledgements
        // -------------------------------------------------------------------------

        "a valid signed message is acknowledged with 202 and handed to the processor" {
            val event = slot<LumisdataEvent>()
            every { processor.accept(capture(event)) } returns true

            send(message(eventId = "event-42")).andExpect(status().isAccepted)

            event.captured.eventId shouldBe "event-42"
            event.captured.identity?.email shouldBe "jane@acme.com"
            event.captured.input?.text shouldBe "What are my missions?"
        }

        "a repeat of an event is acknowledged with 202 again: accepted again, answered once" {
            every { processor.accept(any()) } returnsMany listOf(true, false)

            send(message(eventId = "dup")).andExpect(status().isAccepted)
            send(message(eventId = "dup")).andExpect(status().isAccepted)

            verify(exactly = 2) { processor.accept(any()) }
        }

        "an event that is not a text message is acknowledged with 204 and never processed" {
            listOf("WELCOME", "FEEDBACK", "ACTION", "DELIVERY").forEach { type ->
                send(message(type = type)).andExpect(status().isNoContent)
            }

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a message without text, or with a text that is not TEXT, is acknowledged with 204" {
            val noText = """{"eventId":"e","type":"MESSAGE","identity":{"email":"jane@acme.com"},"input":{"type":"TEXT","text":"   "}}"""
            val noInput = """{"eventId":"e","type":"MESSAGE","identity":{"email":"jane@acme.com"}}"""
            val action = """{"eventId":"e","type":"MESSAGE","identity":{"email":"jane@acme.com"},"input":{"type":"ACTION","text":"go"}}"""

            listOf(noText, noInput, action).forEach { send(it).andExpect(status().isNoContent) }

            verify(exactly = 0) { processor.accept(any()) }
        }

        "a body that is not JSON, or has no event id, is refused with 400 once authenticated" {
            send("not json at all").andExpect(status().isBadRequest)
            send("[]").andExpect(status().isBadRequest)
            send("""{"type":"MESSAGE"}""").andExpect(status().isBadRequest)
            send("""{"eventId":"  ","type":"MESSAGE"}""").andExpect(status().isBadRequest)

            verify(exactly = 0) { processor.accept(any()) }
        }

        "fields the bridge adds are ignored: an unknown field does not fail the parsing" {
            send(message(extra = ""","tenant":{"id":"acme","channel":{"type":"SLACK","teamId":"T1"}},"somethingNew":{"a":1}"""))
                .andExpect(status().isAccepted)
        }

        // -------------------------------------------------------------------------
        // AC-sec2: the request does not choose where things go
        // -------------------------------------------------------------------------

        "a callback URL, a namespace or an agent in the body is accepted and never read" {
            val event = slot<LumisdataEvent>()
            every { processor.accept(capture(event)) } returns true
            val hostile =
                message(
                    extra =
                        ""","answerUrl":"https://evil.example.com/steal","callbackUrl":"https://evil.example.com",""" +
                            """"namespaceId":"99999999-9999-9999-9999-999999999999","agentName":"Evil"""",
                )

            send(hostile).andExpect(status().isAccepted)

            // The event type has no field for any of them, so the processor cannot see them.
            LumisdataEvent::class.java.declaredFields.map { it.name }.toSet().intersect(
                setOf("answerUrl", "callbackUrl", "namespaceId", "agentName"),
            ) shouldBe emptySet()
            event.captured.eventId shouldBe "event-1"
        }

        // -------------------------------------------------------------------------
        // AC-sec1: no user is resolved or created for the bridge
        // -------------------------------------------------------------------------

        "a request to another endpoint resolves, and creates, the caller: the control that makes the next checks mean something" {
            userRepository.count() shouldBe 0L

            mockMvc.perform(get("/api/users/me").header("X-External-User-Id", "control@example.com")).andReturn()

            (userRepository.count() > 0L) shouldBe true
        }

        "a request to the bridge creates no user, with an identity header that would create one anywhere else" {
            userRepository.count() shouldBe 0L

            send(
                message(),
                extraHeaders =
                    mapOf(
                        "X-External-User-Id" to "intruder@example.com",
                        "x-forwarded-email" to "intruder@example.com",
                        "X-Lumisdata-External-Id" to "acme",
                    ),
            ).andExpect(status().isAccepted)

            userRepository.count() shouldBe 0L
            userRepository.findByExternalId("intruder@example.com") shouldBe null
        }

        "a refused request to the bridge creates no user either" {
            send(message(), authorization = null, extraHeaders = mapOf("X-External-User-Id" to "intruder@example.com"))
                .andExpect(status().isUnauthorized)
            send(message(type = "WELCOME"), extraHeaders = mapOf("X-External-User-Id" to "intruder@example.com"))
                .andExpect(status().isNoContent)

            userRepository.count() shouldBe 0L
        }

        "the path of the bridge is the one of the exemption of the authentication filter" {
            LumisdataPaths.EVENTS_PATH shouldBe "/api/integrations/lumisdata/events"
            LumisdataPaths.EVENTS_PATH.startsWith(LumisdataPaths.BASE_PATH_PREFIX) shouldBe true
        }

        "no id of user is invented: the processor receives the event as the bridge sent it, nothing else" {
            val event = slot<LumisdataEvent>()
            every { processor.accept(capture(event)) } returns true

            send(message(), extraHeaders = mapOf("X-External-User-Id" to "intruder@example.com")).andExpect(status().isAccepted)

            event.captured.identity?.email shouldBe "jane@acme.com"
        }
    }
}
