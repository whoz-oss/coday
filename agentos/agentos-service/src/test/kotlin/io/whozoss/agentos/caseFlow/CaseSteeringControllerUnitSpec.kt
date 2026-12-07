package io.whozoss.agentos.caseFlow

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.agent.SteeringMessage
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.http.MediaType
import org.springframework.security.access.AccessDeniedException
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.UUID

/**
 * HTTP dispatch of the steering endpoints with a real [SteeringInboxes]; the WRITE check is the security chain's, see
 * [CaseSteeringControllerSecurityIntegrationSpec]. A user other than the one of the run gets an
 * [AccessDeniedException], which the security chain turns into a 403.
 */
class CaseSteeringControllerUnitSpec :
    StringSpec({
        val mapper = ObjectMapper()
        val caseId = UUID.randomUUID()
        val alice = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice@example.com", firstname = "Alice", lastname = "Martin")
        val bob = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "bob@example.com")

        class Setup(
            val controller: CaseSteeringController,
            val mvc: MockMvc,
            val inboxes: SteeringInboxes,
        )

        fun setup(
            caller: User = alice,
            caseExists: Boolean = true,
        ): Setup {
            val caseService = mockk<CaseService> { every { findById(caseId, false) } returns if (caseExists) Case(namespaceId = UUID.randomUUID()) else null }
            val userService = mockk<UserService> { every { getCurrentUser() } returns caller }
            val inboxes = SteeringInboxes()
            val controller = CaseSteeringController(caseService, inboxes, userService)
            return Setup(controller, MockMvcBuilders.standaloneSetup(controller).build(), inboxes)
        }

        fun Setup.send(content: String) =
            mvc.perform(
                post("/api/cases/$caseId/steering-messages")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"content":${mapper.writeValueAsString(content)}}"""),
            )

        fun waiting() = SteeringMessage(UUID.randomUUID(), Actor(alice.id.toString(), "Alice", ActorRole.USER), emptyList())

        fun Setup.runOf(user: User): SteeringInbox = SteeringInbox(user.id).also { inboxes.register(caseId, it) }

        "a message sent to the run of the caller is queued as the caller's, and its id is answered" {
            val setup = setup()
            val inbox = setup.runOf(alice)

            val body =
                setup
                    .send("Also check b")
                    .andExpect(status().isOk)
                    .andReturn()
                    .response.contentAsString
            val id = mapper.readTree(body).get("id").asText()

            val queued = inbox.takeAll().single()
            queued.id.toString() shouldBe id
            queued.content shouldBe listOf(MessageContent.Text("Also check b"))
            queued.actor.id shouldBe alice.id.toString()
            queued.actor.displayName shouldBe "Alice Martin"
            queued.actor.role shouldBe ActorRole.USER
        }

        "a caller without a name is shown by id, as in a normal message" {
            val setup = setup(caller = bob)
            val inbox = setup.runOf(bob)

            setup.send("hi").andExpect(status().isOk)

            inbox.takeAll().single().actor.displayName shouldBe bob.id.toString()
        }

        "a blank message is refused with a 400, and nothing is queued" {
            val setup = setup()
            val inbox = setup.runOf(alice)

            listOf("", "   ", "\n\t").forEach { setup.send(it).andExpect(status().isBadRequest) }

            inbox.takeAll().shouldBeEmpty()
        }

        "a message of the maximum length is accepted, one character more is refused with a 400" {
            val setup = setup()
            val inbox = setup.runOf(alice)
            val limit = CaseSteeringController.MAX_CONTENT_LENGTH

            setup.send("a".repeat(limit)).andExpect(status().isOk)
            setup.send("a".repeat(limit + 1)).andExpect(status().isBadRequest)

            inbox.takeAll().size shouldBe 1
        }

        "a message for a case that does not exist is a 404" {
            val setup = setup(caseExists = false)
            setup.runOf(alice)

            setup.send("hi").andExpect(status().isNotFound)
            setup.mvc.perform(delete("/api/cases/$caseId/steering-messages/${UUID.randomUUID()}")).andExpect(status().isNotFound)
        }

        "a message is a 409 when no run takes messages: none is running, or its inbox is closed" {
            val setup = setup()

            setup.send("hi").andExpect(status().isConflict)

            setup.runOf(alice).close()
            setup.send("hi").andExpect(status().isConflict)
        }

        "a user other than the one of the run is refused with an access denial, and nothing is queued" {
            val setup = setup(caller = bob)
            val inbox = setup.runOf(alice)
            val others = waiting().also { inbox.offer(it) }

            shouldThrow<AccessDeniedException> { setup.controller.sendSteeringMessage(caseId, SteeringMessageRequest("hi")) }
            shouldThrow<AccessDeniedException> { setup.controller.takeBackSteeringMessage(caseId, others.id) }

            inbox.takeAll() shouldBe listOf(others)
        }

        "a waiting message can be taken back with a 204, once" {
            val setup = setup()
            val inbox = setup.runOf(alice)
            val id = waiting().also { inbox.offer(it) }.id

            setup.mvc.perform(delete("/api/cases/$caseId/steering-messages/$id")).andExpect(status().isNoContent)
            setup.mvc.perform(delete("/api/cases/$caseId/steering-messages/$id")).andExpect(status().isConflict)

            inbox.takeAll().shouldBeEmpty()
        }

        "a message the agent already has cannot be taken back: 409" {
            val setup = setup()
            val inbox = setup.runOf(alice)
            val id = waiting().also { inbox.offer(it) }.id
            inbox.takeAll()

            setup.mvc.perform(delete("/api/cases/$caseId/steering-messages/$id")).andExpect(status().isConflict)
        }

        "a message cannot be taken back once the run is over: 409" {
            val setup = setup()

            setup.mvc.perform(delete("/api/cases/$caseId/steering-messages/${UUID.randomUUID()}")).andExpect(status().isConflict)
        }
    })
