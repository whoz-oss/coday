package io.whozoss.agentos.security.declarative

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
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
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * End-to-end integration tests for the Spring Security infrastructure.
 *
 * Verifies that:
 * - `@PreAuthorize` AOP is wired and fires
 * - `hasPermission(...)` SpEL delegates to [AgentOsPermissionEvaluator] → [PermissionService]
 * - `hasRole('SUPER_ADMIN')` resolves against the `User.isAdmin` flag
 * - `AccessDeniedException` is mapped: 403 by default, 404 when method is `@HideOnAccessDenied`
 *
 * Uses a test-fixture controller registered via [SecurityTestController] (also a `@RestController`,
 * but on a non-conflicting `/__test/` path), so it is only loaded inside this spec context.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class MethodSecurityIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    private val regularUser = User(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        externalId = "alice@example.com",
        email = "alice@example.com",
        isAdmin = false,
    )

    private val superAdmin = User(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        externalId = "root@example.com",
        email = "root@example.com",
        isAdmin = true,
    )

    init {

        // The by-user endpoints carry no @PreAuthorize on the controller: the guard is the @PreAuthorize of
        // CaseServiceImpl.findConcerningUser (super-admin or self). These tests pin it, since nothing else does.
        "a regular user gets 403 on the case list of another user" {
            val otherId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser

            mockMvc.perform(get("/api/cases/by-user/$otherId"))
                .andExpect(status().isForbidden)
        }

        "a regular user can list their own cases by user id" {
            every { userService.getCurrentUser() } returns regularUser

            mockMvc.perform(get("/api/cases/by-user/${regularUser.id}"))
                .andExpect(status().isOk)
        }

        "a regular user gets 403 on the case list of another user by external id" {
            val other = User(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                externalId = "bob@example.com",
                email = "bob@example.com",
                isAdmin = false,
            )
            every { userService.getCurrentUser() } returns regularUser
            every { userService.findByExternalId(other.externalId) } returns other

            mockMvc.perform(get("/api/cases/by-user/external/${other.externalId}"))
                .andExpect(status().isForbidden)
        }

        "the shared-with-me list answers for the caller, with no user to name" {
            every { userService.getCurrentUser() } returns regularUser

            mockMvc.perform(get("/api/cases/shared-with-me"))
                .andExpect(status().isOk)
        }

        "agent message modes require case WRITE, while team (HUMAN) messages only need case READ" {
            val caseId = UUID.randomUUID()
            val userId = regularUser.id.toString()
            every { userService.getCurrentUser() } returns regularUser
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            // READ without WRITE (a guest, or a plain case member): an agent turn is refused with 403, not hidden as 404.
            listOf(
                """{"content":"hello","mode":"AGENT","agentName":"helper"}""",
                """{"content":"hello","agentName":"helper"}""",
                """{"content":"hello"}""",
            ).forEach { body ->
                mockMvc.perform(post("/api/cases/$caseId/messages").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isForbidden)
            }
            // ...while a team message gets through the gate (the case does not exist, so the service answers 404, not 403).
            mockMvc.perform(post("/api/cases/$caseId/messages").contentType(MediaType.APPLICATION_JSON)
                .content("""{"content":"hello","mode":"HUMAN"}"""))
                .andExpect(status().isNotFound)
        }

        "team messages are refused to callers without case READ" {
            val caseId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every { permissionService.hasPermission(regularUser.id.toString(), EntityType.CASE, caseId.toString(), Action.READ) } returns false
            every { permissionService.hasPermission(regularUser.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            mockMvc.perform(post("/api/cases/$caseId/messages").contentType(MediaType.APPLICATION_JSON)
                .content("""{"content":"hello","mode":"HUMAN"}"""))
                .andExpect(status().isForbidden)
        }

        "guest invitation requires case WRITE and is hidden as 404 otherwise" {
            val caseId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every { permissionService.hasPermission(regularUser.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            mockMvc.perform(post("/api/cases/$caseId/guests").contentType(MediaType.APPLICATION_JSON)
                .content("""{"externalId":"jane@example.com","acknowledgedNamespaceRisk":true}"""))
                .andExpect(status().isNotFound)
        }

        "guest candidate search requires case WRITE and is hidden as 404 otherwise" {
            val caseId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every { permissionService.hasPermission(regularUser.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            mockMvc.perform(get("/api/cases/$caseId/guest-candidates").param("query", "ja"))
                .andExpect(status().isNotFound)
        }

        "case discussion replay remains hidden from callers without READ" {
            val caseId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every { permissionService.hasPermission(regularUser.id.toString(), EntityType.CASE, caseId.toString(), Action.READ) } returns false
            mockMvc.perform(get("/api/cases/$caseId"))
                .andExpect(status().isNotFound)
        }

        "endpoint without @PreAuthorize is reachable for any caller" {
            every { userService.getCurrentUser() } returns regularUser

            mockMvc.perform(get("/__test/permit-all"))
                .andExpect(status().isOk)
        }

        "@PreAuthorize hasPermission delegates to AgentOsPermissionEvaluator and grants" {
            val targetId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.hasPermission(regularUser.id.toString(), EntityType.AGENT_CONFIG, targetId.toString(), Action.READ)
            } returns true

            mockMvc.perform(get("/__test/with-permission/$targetId"))
                .andExpect(status().isOk)
        }

        "@PreAuthorize hasPermission returns 403 when permission is denied" {
            val targetId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.hasPermission(regularUser.id.toString(), EntityType.AGENT_CONFIG, targetId.toString(), Action.READ)
            } returns false

            mockMvc.perform(get("/__test/with-permission/$targetId"))
                .andExpect(status().isForbidden)
        }

        "@PreAuthorize hasRole('SUPER_ADMIN') grants access to super-admin" {
            every { userService.getCurrentUser() } returns superAdmin

            mockMvc.perform(get("/__test/admin-only"))
                .andExpect(status().isOk)
        }

        "@PreAuthorize hasRole('SUPER_ADMIN') refuses regular users" {
            every { userService.getCurrentUser() } returns regularUser

            mockMvc.perform(get("/__test/admin-only"))
                .andExpect(status().isForbidden)
        }

        "@HideOnAccessDenied turns 403 into 404 when permission is denied" {
            val targetId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.hasPermission(regularUser.id.toString(), EntityType.AGENT_CONFIG, targetId.toString(), Action.READ)
            } returns false

            mockMvc.perform(get("/__test/hidden/$targetId"))
                .andExpect(status().isNotFound)
        }

        "@HideOnAccessDenied still returns 200 when permission is granted" {
            val targetId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns regularUser
            every {
                permissionService.hasPermission(regularUser.id.toString(), EntityType.AGENT_CONFIG, targetId.toString(), Action.READ)
            } returns true

            mockMvc.perform(get("/__test/hidden/$targetId"))
                .andExpect(status().isOk)
        }
    }
}

/**
 * Test-only controller fixture — not loaded by production component scan because the spec
 * runs in `test` profile and the path `/__test/` collides with no production endpoint.
 */
@RestController
@RequestMapping("/__test", produces = [MediaType.APPLICATION_JSON_VALUE])
class SecurityTestController {

    @GetMapping("/permit-all")
    fun permitAll(): Map<String, String> = mapOf("status" to "ok")

    @GetMapping("/with-permission/{id}")
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'READ')")
    fun withPermission(@PathVariable id: UUID): Map<String, String> = mapOf("id" to id.toString())

    @GetMapping("/admin-only")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    fun adminOnly(): Map<String, String> = mapOf("status" to "admin")

    @GetMapping("/hidden/{id}")
    @PreAuthorize("hasPermission(#id, 'AgentConfig', 'READ')")
    @HideOnAccessDenied
    fun hidden(@PathVariable id: UUID): Map<String, String> = mapOf("id" to id.toString())
}
