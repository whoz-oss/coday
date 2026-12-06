package io.whozoss.agentos.usage

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

/** Real HTTP authorization and Neo4j for the usage analytics endpoints; only request identity is substituted. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = ["agentos.usage.enabled=true"])
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class UsageAnalyticsControllerIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mvc: MockMvc

    @Autowired lateinit var cases: CaseRepository

    @Autowired lateinit var namespaces: NamespaceService

    @Autowired lateinit var records: UsageRecordService

    @Autowired lateinit var permissions: PermissionService

    @Autowired lateinit var users: UserRepository

    @MockkBean(relaxed = true)
    lateinit var identity: UserService

    private lateinit var namespace: Namespace
    private lateinit var caseId: UUID
    private lateinit var member: User
    private lateinit var namespaceAdmin: User
    private lateinit var superAdmin: User

    private val from = Instant.now().minusSeconds(3600).toString()
    private val to = Instant.now().plusSeconds(3600).toString()

    private fun newUser(isAdmin: Boolean = false): User =
        users.save(User(externalId = "usage-${UUID.randomUUID()}", email = "usage@example.com", isAdmin = isAdmin))

    private fun actAs(user: User) {
        every { identity.getCurrentUser() } returns user
        every { identity.findById(user.id) } returns user
    }

    private fun usage(user: User, tokens: Long) {
        records.create(
            UsageRecord(
                namespaceId = namespace.id,
                caseId = caseId,
                userId = user.id,
                source = UsageSource.LLM,
                outcome = UsageOutcome.COMPLETED,
                agentName = "alpha",
                apiModelName = "gpt-4",
                totalTokens = tokens,
                cost = 0.5,
            ),
        )
    }

    init {
        beforeEach {
            member = newUser()
            namespaceAdmin = newUser()
            superAdmin = newUser(isAdmin = true)
            // The namespace is created on behalf of a real identity, like the other integration specs.
            actAs(superAdmin)
            namespace = namespaces.create(Namespace(externalId = "usage-${UUID.randomUUID()}", name = "Usage test"))
            caseId = cases.save(Case(namespaceId = namespace.id)).id
            permissions.grantPermission(member.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), PermissionRelation.MEMBER)
            permissions.grantPermission(namespaceAdmin.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), PermissionRelation.ADMIN)
        }

        "the platform view is reserved to super-admins" {
            actAs(member)
            mvc.perform(get("/api/usage-analytics/platform").param("from", from).param("to", to)).andExpect(status().isForbidden)
            actAs(namespaceAdmin)
            mvc.perform(get("/api/usage-analytics/platform").param("from", from).param("to", to)).andExpect(status().isForbidden)

            actAs(superAdmin)
            mvc.perform(get("/api/usage-analytics/platform").param("from", from).param("to", to)).andExpect(status().isOk)
        }

        "the namespace view needs namespace admin rights, a plain member is refused" {
            usage(member, 100L)
            val path = "/api/usage-analytics/namespaces/${namespace.id}"

            actAs(member)
            mvc.perform(get(path).param("from", from).param("to", to)).andExpect(status().isForbidden)

            actAs(namespaceAdmin)
            mvc
                .perform(get(path).param("from", from).param("to", to))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.totals.totalTokens").value(100))
        }

        "any user gets the my usage view and it counts only their own records" {
            usage(member, 100L)
            usage(namespaceAdmin, 7000L)

            actAs(member)
            mvc
                .perform(get("/api/usage-analytics/me").param("from", from).param("to", to).param("userId", namespaceAdmin.id.toString()))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.totals.totalTokens").value(100))
                .andExpect(jsonPath("$.activeUsers").value(1))

            actAs(namespaceAdmin)
            mvc
                .perform(get("/api/usage-analytics/me").param("from", from).param("to", to))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.totals.totalTokens").value(7000))
        }
    }
}
