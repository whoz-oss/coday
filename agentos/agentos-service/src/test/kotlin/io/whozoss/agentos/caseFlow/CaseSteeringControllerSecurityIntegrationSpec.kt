package io.whozoss.agentos.caseFlow

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/**
 * The steering endpoints on the real security chain (issue #1785): `@PreAuthorize` WRITE on the case, refused with a
 * 403 and never hidden as a 404, exactly as the endpoint that sends a normal message to an agent (see
 * `MethodSecurityIntegrationSpec`). Users and permissions are mocked, so a guest or a plain case member is a caller with
 * READ and no WRITE. A caller who passes the gate meets the controller: 409 when no run takes messages, 403 when the
 * run is another user's, 200 for the user of the run.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class CaseSteeringControllerSecurityIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var inboxes: SteeringInboxes

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    @MockkBean(relaxed = true) lateinit var caseService: CaseService

    private fun user(name: String) = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "$name@example.com", email = "$name@example.com")

    private val owner = user("owner")
    private val other = user("other")

    private fun grant(
        caller: User,
        caseId: UUID,
        read: Boolean,
        write: Boolean,
    ) {
        every { userService.getCurrentUser() } returns caller
        every { permissionService.hasPermission(caller.id.toString(), EntityType.CASE, caseId.toString(), Action.READ) } returns read
        every { permissionService.hasPermission(caller.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns write
        every { caseService.findById(caseId, false) } returns Case(metadata = EntityMetadata(id = caseId), namespaceId = UUID.randomUUID())
    }

    private fun send(caseId: UUID) =
        mockMvc.perform(post("/api/cases/$caseId/steering-messages").contentType(MediaType.APPLICATION_JSON).content("""{"content":"hello"}"""))

    private fun takeBack(caseId: UUID) = mockMvc.perform(delete("/api/cases/$caseId/steering-messages/${UUID.randomUUID()}"))

    init {
        "a caller without WRITE or READ on the case is refused with a 403, not hidden as a 404" {
            val caseId = UUID.randomUUID()
            grant(owner, caseId, read = false, write = false)

            send(caseId).andExpect(status().isForbidden)
            takeBack(caseId).andExpect(status().isForbidden)
        }

        "a caller who only has READ on the case, a case member or a guest, is refused with a 403, as for a normal message" {
            val caseId = UUID.randomUUID()
            grant(owner, caseId, read = true, write = false)

            send(caseId).andExpect(status().isForbidden)
            takeBack(caseId).andExpect(status().isForbidden)
            mockMvc
                .perform(post("/api/cases/$caseId/messages").contentType(MediaType.APPLICATION_JSON).content("""{"content":"hello"}"""))
                .andExpect(status().isForbidden)
        }

        "a caller with WRITE reaches the controller: 409 when no run takes messages" {
            val caseId = UUID.randomUUID()
            grant(owner, caseId, read = true, write = true)

            send(caseId).andExpect(status().isConflict)
            takeBack(caseId).andExpect(status().isConflict)
        }

        "a caller with WRITE who is not the user of the run is refused with a 403, the user of the run is served" {
            val caseId = UUID.randomUUID()
            inboxes.register(caseId, SteeringInbox(owner.id))
            try {
                grant(other, caseId, read = true, write = true)
                send(caseId).andExpect(status().isForbidden)
                takeBack(caseId).andExpect(status().isForbidden)

                grant(owner, caseId, read = true, write = true)
                send(caseId).andExpect(status().isOk)
            } finally {
                inboxes.find(caseId)?.let { inboxes.release(caseId, it) }
            }
        }
    }
}
