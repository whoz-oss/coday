package io.whozoss.agentos.caseFlow

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import java.util.UUID

/**
 * Who may address an agent of a case, with the real permission graph (no permissive stub) and a caller that is no
 * super-admin: a namespace MEMBER who is also a MEMBER of the case is not refused (it used to be a 403, Case WRITE
 * was required), while a user with a relation on the case but none on its namespace (a guest) is.
 *
 * [UserService] is mocked, as in `ScheduledPromptControllerPermissionIntegrationSpec`, to choose the caller of each
 * test; the users are also written to Neo4j so that the permission queries find them. It is a spec of its own, not
 * part of `CaseMembershipMvcIntegrationSpec`, because that one runs as the local super-admin identity.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class CaseMemberAddressesAgentMvcIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var caseService: CaseService

    @Autowired lateinit var caseEventService: CaseEventService

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var userRepository: UserRepository

    @MockkBean(relaxed = true) lateinit var userService: UserService

    private fun newUser(label: String): User {
        val id = UUID.randomUUID()
        return userRepository.save(
            User(
                metadata = EntityMetadata(id = id),
                externalId = "$label-$id@example.com",
                email = "$label-$id@example.com",
                isAdmin = false,
            ),
        )
    }

    /** The caller of the next requests; the guest policy reads the user back through [UserService.findByIds]. */
    private fun callAs(user: User) {
        every { userService.getCurrentUser() } returns user
        every { userService.findById(user.id) } returns user
        every { userService.findByIds(any()) } answers { firstArg<Collection<UUID>>().filter { it == user.id }.map { user } }
    }

    private fun newCaseOf(
        namespace: Namespace,
        user: User,
    ): UUID {
        val case = caseService.create(Case(namespaceId = namespace.id, title = "shared"))
        permissionService.grantPermission(user.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.MEMBER)
        return case.id
    }

    private fun newNamespace(): Namespace =
        namespaceService.create(Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "ns-${UUID.randomUUID()}"))

    private val addressAgent = """{"content":"hello","mode":"AGENT","agentName":"nobody"}"""

    private fun postMessage(
        caseId: UUID,
        body: String,
    ) = mockMvc
        .perform(post("/api/cases/$caseId/messages").contentType(MediaType.APPLICATION_JSON).content(body))
        .andReturn()
        .response.status

    init {
        // Creating a namespace or a case may read the current user: give the mock a real one before each test.
        beforeEach { callAs(newUser("setup")) }

        "a namespace MEMBER who is a case MEMBER can address an agent: refused for the agent, never for the permission" {
            val ns = newNamespace()
            val member = newUser("member")
            permissionService.grantPermission(member.id.toString(), EntityType.NAMESPACE, ns.id.toString(), PermissionRelation.MEMBER)
            val caseId = newCaseOf(ns, member)
            callAs(member)

            // Gone through the permission gate: no agent called "nobody" is deployed, which is a 400 of the service.
            postMessage(caseId, addressAgent) shouldBe 400
        }

        "the model and the effort of a message are accepted from a case MEMBER, a model that does not resolve included" {
            val ns = newNamespace()
            val member = newUser("member")
            permissionService.grantPermission(member.id.toString(), EntityType.NAMESPACE, ns.id.toString(), PermissionRelation.MEMBER)
            val caseId = newCaseOf(ns, member)
            callAs(member)

            postMessage(caseId, """{"content":"hello","mode":"AGENT","agentName":"nobody","modelName":"gone","reasoningEffort":"HIGH"}""") shouldBe 400

            // Nothing but the unavailable agent stops it: the choice itself is not what is refused, and no 403.
            caseEventService.findByParent(caseId).filterIsInstance<MessageEvent>() shouldBe emptyList()
        }

        "a guest of the case, with no relation on its namespace, is refused with 403 and nothing is stored" {
            val ns = newNamespace()
            val guest = newUser("guest")
            val caseId = newCaseOf(ns, guest)
            callAs(guest)

            postMessage(caseId, addressAgent) shouldBe 403
            postMessage(caseId, """{"content":"hello"}""") shouldBe 403
            caseEventService.findByParent(caseId).filterIsInstance<MessageEvent>() shouldBe emptyList()
        }

        "a guest can still post a HUMAN message" {
            val ns = newNamespace()
            val guest = newUser("guest")
            val caseId = newCaseOf(ns, guest)
            callAs(guest)

            postMessage(caseId, """{"content":"hello","mode":"HUMAN"}""") shouldBe 200
        }

        "a user with no relation on the case cannot reach it" {
            val ns = newNamespace()
            val owner = newUser("owner")
            val outsider = newUser("outsider")
            val caseId = newCaseOf(ns, owner)
            callAs(outsider)

            postMessage(caseId, addressAgent) shouldBe 403
        }

        "interrupt follows the same rule: a non-guest member may stop a run, a guest may not" {
            val ns = newNamespace()
            val member = newUser("member")
            val guest = newUser("guest")
            permissionService.grantPermission(member.id.toString(), EntityType.NAMESPACE, ns.id.toString(), PermissionRelation.MEMBER)
            val caseId = newCaseOf(ns, member)
            permissionService.grantPermission(guest.id.toString(), EntityType.CASE, caseId.toString(), PermissionRelation.MEMBER)

            callAs(member)
            val asMember = mockMvc.perform(post("/api/cases/$caseId/interrupt")).andReturn().response.status
            (asMember != 403) shouldBe true

            callAs(guest)
            mockMvc.perform(post("/api/cases/$caseId/interrupt")).andReturn().response.status shouldBe 403
        }
    }
}
