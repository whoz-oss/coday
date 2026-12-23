package io.whozoss.agentos.chatbridge

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.datatest.withData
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
 * The endpoint of the chat bridge through the whole web stack (security chain, authentication filter, controller), with
 * the processor mocked: who is let in, what is acknowledged with which status, and what reaches the processor.
 *
 * A bridge request must not create a user; a control request to another endpoint shows the user count can move.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = [
        "agentos.chat-bridge.enabled=true",
        "agentos.chat-bridge.inbound-token=test-inbound-token",
        "agentos.chat-bridge.signing-secret=test-signing-secret-0123456789abcdef",
        "agentos.chat-bridge.answer-url=http://localhost:9/product/answers",
    ],
)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ChatBridgeControllerMvcIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var driver: Driver

    @MockkBean lateinit var bridgeEventProcessor: ChatBridgeEventProcessor

    private val token = "test-inbound-token"
    private val secret = "test-signing-secret-0123456789abcdef"
    private val scheme = ChatBridgeProperties.SignatureScheme()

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
        signature: String? = ChatBridgeSignature.sign(scheme, signatureSecret, timestamp ?: "0", body.toByteArray(Charsets.UTF_8)),
        extraHeaders: Map<String, String> = emptyMap(),
    ) = mockMvc.perform(
        post(ChatBridgePaths.EVENTS_PATH)
            .contentType(MediaType.APPLICATION_JSON)
            .content(body.toByteArray(Charsets.UTF_8))
            .apply {
                authorization?.let { header("Authorization", it) }
                timestamp?.let { header(scheme.timestampHeader, it) }
                signature?.let { header(scheme.signatureHeader, it) }
                extraHeaders.forEach { (name, value) -> header(name, value) }
            },
    )

    init {
        beforeEach {
            Neo4jContainerSupport.clearDatabase(driver)
            clearMocks(bridgeEventProcessor)
            every { bridgeEventProcessor.accept(any()) } returns true
        }

        "a request without any authentication is refused with 401 and reaches nobody" {
            val body = message()

            send(body, authorization = null, timestamp = null, signature = null).andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a request that is not JSON and has no credentials gets the same 401 as any stranger" {
            mockMvc
                .perform(post(ChatBridgePaths.EVENTS_PATH).contentType(MediaType.TEXT_PLAIN).content("hello"))
                .andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a wrong bearer token is refused with 401, even with a valid signature" {
            send(message(), authorization = "Bearer not-the-token").andExpect(status().isUnauthorized)
            send(message(), authorization = "Basic $token").andExpect(status().isUnauthorized)
            send(message(), authorization = token).andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a missing token is refused with 401, even with a valid signature" {
            send(message(), authorization = null).andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a bad signature is refused with 401, even with the right token" {
            send(message(), signatureSecret = "another-secret").andExpect(status().isUnauthorized)
            send(message(), signature = "v0=" + "0".repeat(64)).andExpect(status().isUnauthorized)
            send(message(), signature = null).andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a body altered after it was signed is refused with 401" {
            val timestamp = now()
            val signed = message(eventId = "signed")
            val signature = ChatBridgeSignature.sign(scheme, secret, timestamp, signed.toByteArray(Charsets.UTF_8))

            send(message(eventId = "altered"), timestamp = timestamp, signature = signature).andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a timestamp that is not a number is refused with 401" {
            send(message(), timestamp = "yesterday").andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        withData(
            nameFn = { "a timestamp ${if (it < 0) "${-it} seconds in the past" else "$it seconds in the future"} is refused with 401, even when it is signed" },
            -301L, 301L,
        ) { offset ->
            send(message(), timestamp = (Instant.now().epochSecond + offset).toString()).andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a body over the cap is refused with 401 and reaches nobody, even when it is properly signed" {
            val padding = "x".repeat(ChatBridgeController.MAX_BODY_BYTES)
            val oversized = message(extra = ""","padding":"$padding"""")

            (oversized.toByteArray(Charsets.UTF_8).size > ChatBridgeController.MAX_BODY_BYTES) shouldBe true
            send(oversized).andExpect(status().isUnauthorized)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a request that is refused says nothing: an empty body" {
            val body = send(message(), authorization = "Bearer nope").andReturn().response.contentAsString

            body shouldBe ""
        }

        "an empty request is refused with 401, not an error" {
            mockMvc.perform(post(ChatBridgePaths.EVENTS_PATH)).andExpect(status().isUnauthorized)
        }

        "a valid signed message is acknowledged with 202 and handed to the processor" {
            val event = slot<ChatBridgeEvent>()
            every { bridgeEventProcessor.accept(capture(event)) } returns true

            send(message(eventId = "event-42")).andExpect(status().isAccepted)

            event.captured.eventId shouldBe "event-42"
            event.captured.identity?.email shouldBe "jane@acme.com"
            event.captured.input?.text shouldBe "What are my missions?"
        }

        "a repeat of an event is acknowledged with 202 again: accepted again, answered once" {
            every { bridgeEventProcessor.accept(any()) } returnsMany listOf(true, false)

            send(message(eventId = "dup")).andExpect(status().isAccepted)
            send(message(eventId = "dup")).andExpect(status().isAccepted)

            verify(exactly = 2) { bridgeEventProcessor.accept(any()) }
        }

        withData(
            nameFn = { "an event of type $it is acknowledged with 204 and never processed" },
            "WELCOME", "FEEDBACK", "ACTION", "DELIVERY",
        ) { type ->
            send(message(type = type)).andExpect(status().isNoContent)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "an event type or an input type the bridge adds later is acknowledged with 204, not an error" {
            send(message(type = "SOMETHING_NEW")).andExpect(status().isNoContent)
            val newInput = """{"eventId":"e","type":"MESSAGE","identity":{"email":"jane@acme.com"},"input":{"type":"SOMETHING_NEW","text":"hi"}}"""
            send(newInput).andExpect(status().isNoContent)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        withData(
            nameFn = { (name, _) -> "a message $name is acknowledged with 204" },
            "with a blank text" to """{"eventId":"e","type":"MESSAGE","identity":{"email":"jane@acme.com"},"input":{"type":"TEXT","text":"   "}}""",
            "without input" to """{"eventId":"e","type":"MESSAGE","identity":{"email":"jane@acme.com"}}""",
            "with an input that is not TEXT" to """{"eventId":"e","type":"MESSAGE","identity":{"email":"jane@acme.com"},"input":{"type":"ACTION","text":"go"}}""",
        ) { (_, body) ->
            send(body).andExpect(status().isNoContent)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "a body that is not JSON, or has no event id, is refused with 400 once authenticated" {
            send("not json at all").andExpect(status().isBadRequest)
            send("[]").andExpect(status().isBadRequest)
            send("""{"type":"MESSAGE"}""").andExpect(status().isBadRequest)
            send("""{"eventId":"  ","type":"MESSAGE"}""").andExpect(status().isBadRequest)

            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "fields the bridge adds are ignored: an unknown field does not fail the parsing" {
            send(message(extra = ""","tenant":{"id":"acme","channel":{"type":"SLACK","teamId":"T1"}},"somethingNew":{"a":1}"""))
                .andExpect(status().isAccepted)
        }

        "a callback URL, a namespace or an agent in the body is accepted and never read" {
            val event = slot<ChatBridgeEvent>()
            every { bridgeEventProcessor.accept(capture(event)) } returns true
            val hostile =
                message(
                    extra =
                        ""","answerUrl":"https://evil.example.com/steal","callbackUrl":"https://evil.example.com",""" +
                            """"namespaceId":"99999999-9999-9999-9999-999999999999","agentName":"Evil"""",
                )

            send(hostile).andExpect(status().isAccepted)

            // The event type has no such fields, so the processor cannot see them.
            ChatBridgeEvent::class.java.declaredFields.map { it.name }.toSet().intersect(
                setOf("answerUrl", "callbackUrl", "namespaceId", "agentName"),
            ) shouldBe emptySet()
            event.captured.eventId shouldBe "event-1"
        }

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

        "the events URL is the chat-bridge one, and the earlier vendor-named URL is not mapped" {
            ChatBridgePaths.EVENTS_PATH shouldBe "/api/integrations/chat-bridge/events"

            val body = message()
            val timestamp = now()
            val status =
                mockMvc
                    .perform(
                        post("/api/integrations/lumisdata/events")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body.toByteArray(Charsets.UTF_8))
                            .header("Authorization", "Bearer $token")
                            .header(scheme.timestampHeader, timestamp)
                            .header(scheme.signatureHeader, ChatBridgeSignature.sign(scheme, secret, timestamp, body.toByteArray(Charsets.UTF_8))),
                    ).andReturn()
                    .response
                    .status

            (status in setOf(202, 204, 401)) shouldBe false
            verify(exactly = 0) { bridgeEventProcessor.accept(any()) }
        }

        "the path of the bridge is the one of the exemption of the authentication filter" {
            ChatBridgePaths.EVENTS_PATH shouldBe "/api/integrations/chat-bridge/events"
            ChatBridgePaths.EVENTS_PATH.startsWith(ChatBridgePaths.BASE_PATH_PREFIX) shouldBe true
        }

        "the namespace is the signed tenant id: the unsigned External-Id header, whatever it says, changes nothing" {
            val event = slot<ChatBridgeEvent>()
            every { bridgeEventProcessor.accept(capture(event)) } returns true

            send(
                message(extra = ""","tenant":{"id":"acme-42"}"""),
                extraHeaders = mapOf("X-Lumisdata-External-Id" to "other-customer"),
            ).andExpect(status().isAccepted)

            event.captured.tenant?.id shouldBe "acme-42"
        }

        "no id of user is invented: the processor receives the event as the bridge sent it, nothing else" {
            val event = slot<ChatBridgeEvent>()
            every { bridgeEventProcessor.accept(capture(event)) } returns true

            send(message(), extraHeaders = mapOf("X-External-User-Id" to "intruder@example.com")).andExpect(status().isAccepted)

            event.captured.identity?.email shouldBe "jane@acme.com"
        }
    }
}
