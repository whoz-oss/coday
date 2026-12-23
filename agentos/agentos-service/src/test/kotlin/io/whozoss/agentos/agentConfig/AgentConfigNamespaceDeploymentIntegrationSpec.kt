package io.whozoss.agentos.agentConfig

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * Integration test of the `deployedOnNamespace` field of `/api/agent-configs`, with the real permission chain and
 * the embedded Neo4j: the field reads and writes the `DEPLOYED_TO` link between an agent and its namespace.
 *
 * Same setup as [io.whozoss.agentos.prompt.PromptControllerPermissionIntegrationSpec]: real users and namespace,
 * only [UserService] is mocked to choose who the caller is.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class AgentConfigNamespaceDeploymentIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var agentConfigService: AgentConfigService

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var userRepository: UserRepository

    @MockkBean(relaxed = true) lateinit var userService: UserService

    private lateinit var namespaceAdmin: User
    private lateinit var member: User
    private lateinit var namespace: Namespace

    private fun newUser(label: String): User {
        val id = UUID.randomUUID()
        return User(
            metadata = EntityMetadata(id = id),
            externalId = "$label-$id@example.com",
            email = "$label-$id@example.com",
            isAdmin = false,
        ).also {
            userRepository.save(it)
            every { userService.findById(id) } returns it
        }
    }

    /** Creates an enabled agent through the API as the current caller and returns its id. */
    private fun createAgent(deployedOnNamespace: Boolean? = null): String {
        val field = deployedOnNamespace?.let { ""","deployedOnNamespace":$it""" }.orEmpty()
        val body =
            mockMvc
                .perform(
                    post("/api/agent-configs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            """{"namespaceId":"${namespace.id}","name":"agent-${UUID.randomUUID()}","modelName":"BIG","enabled":true$field}""",
                        ),
                ).andReturn()
                .response.contentAsString
        return jacksonObjectMapper().readTree(body)["id"].asString()
    }

    private fun putAgent(
        id: String,
        fields: String,
    ) = put("/api/agent-configs/$id")
        .contentType(MediaType.APPLICATION_JSON)
        .content("""{"name":"agent-$id","modelName":"BIG"$fields}""")

    private fun deployedIds() = namespaceService.findDeployedAgentIds(namespace.id).map { it.toString() }

    init {
        beforeEach {
            namespaceAdmin = newUser("ns-admin")
            member = newUser("member")
            every { userService.getCurrentUser() } returns namespaceAdmin
            namespace =
                namespaceService.create(
                    Namespace(
                        metadata = EntityMetadata(id = UUID.randomUUID()),
                        externalId = "deploy-ns-${UUID.randomUUID()}",
                        name = "Deployment namespace",
                    ),
                )
            permissionService.grantPermission(
                namespaceAdmin.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.ADMIN,
            )
            permissionService.grantPermission(
                member.id.toString(),
                EntityType.NAMESPACE,
                namespace.id.toString(),
                PermissionRelation.MEMBER,
            )
        }

        "a namespace admin deploys and undeploys an agent, and the resolution follows at once" {
            val id = createAgent()
            mockMvc
                .perform(get("/api/agent-configs/$id"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.deployedOnNamespace").value(false))
            agentConfigService
                .findDeployedByNamespaceIdAndUserIdAndName(namespace.id, member.id)
                .map { it.id.toString() } shouldNotContain id

            mockMvc
                .perform(putAgent(id, ""","enabled":true,"deployedOnNamespace":true"""))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.deployedOnNamespace").value(true))
            mockMvc
                .perform(get("/api/agent-configs/$id"))
                .andExpect(jsonPath("$.deployedOnNamespace").value(true))
            // A plain member with no user group now gets the agent.
            agentConfigService
                .findDeployedByNamespaceIdAndUserIdAndName(namespace.id, member.id)
                .map { it.id.toString() } shouldContain id

            mockMvc
                .perform(putAgent(id, ""","enabled":true,"deployedOnNamespace":false"""))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.deployedOnNamespace").value(false))
            agentConfigService
                .findDeployedByNamespaceIdAndUserIdAndName(namespace.id, member.id)
                .map { it.id.toString() } shouldNotContain id
        }

        "create deploys only with deployedOnNamespace true" {
            val deployed = createAgent(deployedOnNamespace = true)
            val notDeployed = createAgent(deployedOnNamespace = false)

            deployedIds() shouldContain deployed
            deployedIds() shouldNotContain notDeployed
        }

        "a PUT without the field keeps the deployment" {
            val id = createAgent(deployedOnNamespace = true)

            mockMvc
                .perform(putAgent(id, ""","description":"edited""""))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.deployedOnNamespace").value(true))
            deployedIds() shouldContain id
        }

        "saving a disabled agent undeploys it whatever the field says" {
            val id = createAgent(deployedOnNamespace = true)

            mockMvc
                .perform(putAgent(id, ""","enabled":false,"deployedOnNamespace":true"""))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.deployedOnNamespace").value(false))
            deployedIds() shouldNotContain id
        }

        "disabling then enabling an agent leaves it undeployed" {
            val id = createAgent(deployedOnNamespace = true)

            mockMvc
                .perform(post("/api/agent-configs/$id/disable"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.deployedOnNamespace").value(false))
            mockMvc
                .perform(post("/api/agent-configs/$id/enable"))
                .andExpect(status().isOk)
            mockMvc
                .perform(get("/api/agent-configs/$id"))
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.deployedOnNamespace").value(false))
            deployedIds() shouldNotContain id
        }

        "a member cannot change the deployment" {
            val id = createAgent()
            every { userService.getCurrentUser() } returns member

            mockMvc
                .perform(putAgent(id, ""","enabled":true,"deployedOnNamespace":true"""))
                .andExpect(status().isForbidden)
            deployedIds() shouldNotContain id
        }

        "an agent deployed through the namespace endpoint reads as deployed" {
            val id = createAgent()
            namespaceService.deployAgents(namespace.id, listOf(UUID.fromString(id)))

            mockMvc
                .perform(get("/api/agent-configs/by-parentId/${namespace.id}"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$[?(@.id == '$id')].deployedOnNamespace").value(true))
        }
    }
}
