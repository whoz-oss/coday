package io.whozoss.agentos.caseFlow

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/** The statuses of the steering endpoints behind the real security chain. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class CaseSteeringControllerSecurityIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    @MockkBean(relaxed = true) lateinit var caseService: CaseService

    init {
        val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "a@example.com", email = "a@example.com")
        data class Expected(val write: Boolean, val inbox: SteeringInbox?, val sent: Int, val takenBack: Int)
        mapOf(
            "without WRITE on the case" to Expected(false, SteeringInbox(user.id), 403, 403),
            "when no agent runs" to Expected(true, null, 409, 409),
            "when the run is another user's" to Expected(true, SteeringInbox(UUID.randomUUID()), 403, 403),
            "for the user of the run" to Expected(true, SteeringInbox(user.id), 200, 204),
        ).forEach { (name, expected) ->
            "$name, sending answers ${expected.sent} and taking back ${expected.takenBack}" {
                val caseId = UUID.randomUUID()
                every { userService.getCurrentUser() } returns user
                every { permissionService.hasPermission(user.id.toString(), EntityType.CASE, caseId.toString(), Action.READ) } returns true
                every { permissionService.hasPermission(user.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns expected.write
                every { caseService.findById(caseId, any()) } returns Case(metadata = EntityMetadata(id = caseId), namespaceId = UUID.randomUUID())
                every { caseService.findActiveRuntime(caseId) } returns mockk { every { steeringInbox } returns expected.inbox }
                val url = "/api/cases/$caseId/steering-messages"

                val body =
                    mockMvc
                        .perform(post(url).contentType(MediaType.APPLICATION_JSON).content("""{"content":"Also b"}"""))
                        .andExpect(status().`is`(expected.sent))
                        .andReturn().response.contentAsString
                val id = Regex("\"id\":\"([^\"]+)\"").find(body)?.groupValues?.get(1) ?: UUID.randomUUID()
                mockMvc.perform(delete("$url/$id")).andExpect(status().`is`(expected.takenBack))
            }
        }
    }
}
