package io.whozoss.agentos.configFile

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.filesystemEntityId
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
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.databind.node.JsonNodeFactory
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

/**
 * [ConfigFileController] through the real permission chain (embedded Neo4j): the list is open to the
 * namespace's members, a diff requires MAINTAIN on an agent, skill or prompt and WRITE on an integration, like their
 * YAML exports. The per-role matrix is in `NamespaceRoleMatrixIntegrationSpec`.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ConfigFileControllerPermissionIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var agentConfigService: AgentConfigService

    @Autowired lateinit var integrationConfigService: IntegrationConfigService

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var userRepository: UserRepository

    @MockkBean(relaxed = true) lateinit var userService: UserService

    private lateinit var alice: User
    private lateinit var namespace: Namespace
    private lateinit var agent: AgentConfig
    private lateinit var integration: IntegrationConfig
    private lateinit var configRoot: java.nio.file.Path

    private fun hashOf(diffPath: String): String {
        val body = mockMvc.perform(get(diffPath)).andExpect(status().isOk).andReturn().response.contentAsString
        return Regex("\"hash\":\"([0-9a-f]+)\"").find(body)!!.groupValues[1]
    }

    private fun user(isAdmin: Boolean = false): User {
        val id = UUID.randomUUID()
        return userRepository.save(
            User(metadata = EntityMetadata(id = id), externalId = "u-$id@example.com", email = "u-$id@example.com", isAdmin = isAdmin),
        )
    }

    private fun grant(relation: PermissionRelation) =
        permissionService.grantPermission(alice.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), relation)

    init {
        beforeEach {
            alice = user()
            every { userService.getCurrentUser() } returns alice
            every { userService.findById(alice.id) } returns alice

            // The copies are created before the namespace points at its files: with the files visible,
            // the uniqueness checks would refuse them.
            namespace =
                namespaceService.create(
                    Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "ns-${UUID.randomUUID()}", name = "ns"),
                )
            agent =
                agentConfigService.create(
                    AgentConfig(namespaceId = namespace.id, name = "coday", modelName = "BIG", instructions = "Answer in French."),
                )
            integration =
                integrationConfigService.create(
                    IntegrationConfig(
                        namespaceId = namespace.id,
                        name = "repo",
                        integrationType = "FILE_ACCESS",
                        parameters = JsonNodeFactory.instance.objectNode().put("rootPath", "/srv/code"),
                    ),
                )
            val root = Files.createTempDirectory("config-file-permissions")
            root.resolve("agents").createDirectories().resolve("coday.yaml").writeText("name: coday\nmodelName: BIG\n")
            root
                .resolve("integrations")
                .createDirectories()
                .resolve("repo.yaml")
                .writeText("name: repo\nintegrationType: FILE_ACCESS\nparameters:\n  rootPath: /srv/code\n")
            namespace = namespaceService.update(namespace.copy(configPath = root.toString()))
            configRoot = root
        }

        "a namespace member lists its config files and sees the copies that mask them" {
            grant(PermissionRelation.MEMBER)

            mockMvc
                .perform(get("/api/namespaces/${namespace.id}/config-files"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].kind").value("AGENT"))
                .andExpect(jsonPath("$[0].path").value("agents/coday.yaml"))
                .andExpect(jsonPath("$[0].state").value("OVERRIDDEN"))
                .andExpect(jsonPath("$[0].configId").value(agent.id.toString()))
                .andExpect(jsonPath("$[0].modified").value(true))
                .andExpect(jsonPath("$[1].kind").value("INTEGRATION"))
                .andExpect(jsonPath("$[1].modified").value(false))
        }

        "a user outside the namespace cannot list its config files" {
            mockMvc.perform(get("/api/namespaces/${namespace.id}/config-files")).andExpect(status().isForbidden)
        }

        "a namespace admin gets the diff of an agent and of an integration" {
            grant(PermissionRelation.ADMIN)

            mockMvc
                .perform(get("/api/agent-configs/${agent.id}/file-diff"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("agents/coday.yaml"))
                .andExpect(jsonPath("$.modified").value(true))
            mockMvc
                .perform(get("/api/integration-configs/${integration.id}/file-diff"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.modified").value(false))
        }

        "a namespace member cannot get a diff, which shows the config like its export" {
            grant(PermissionRelation.MEMBER)

            mockMvc.perform(get("/api/agent-configs/${agent.id}/file-diff")).andExpect(status().isNotFound)
            mockMvc.perform(get("/api/integration-configs/${integration.id}/file-diff")).andExpect(status().isNotFound)
        }
    
        "a namespace admin writes a copy to its file, and AgentOS reads the file again" {
            grant(PermissionRelation.ADMIN)
            val hash = hashOf("/api/agent-configs/${agent.id}/file-diff")

            mockMvc
                .perform(
                    post("/api/agent-configs/${agent.id}/write-to-file")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"expectedHash":"$hash"}"""),
                ).andExpect(status().isOk)
                .andExpect(jsonPath("$.written").value(true))
                .andExpect(jsonPath("$.copyDeleted").value(true))

            Files.readString(configRoot.resolve("agents/coday.yaml")) shouldContain "Answer in French."
            mockMvc
                .perform(get("/api/namespaces/${namespace.id}/config-files"))
                .andExpect(jsonPath("$[0].state").value("FILE"))
        }

        "a file agent saved again after its copy was discarded, or written to its file, makes a new copy" {
            // A file agent has no node through which the permission chain reaches its namespace: saving
            // it, which makes its copy, is a super-admin's.
            alice = user(isAdmin = true)
            every { userService.getCurrentUser() } returns alice
            every { userService.findById(alice.id) } returns alice
            configRoot.resolve("agents/designer.yaml").writeText("name: designer\nmodelName: BIG\ndescription: from the file\n")
            val id = filesystemEntityId(FilesystemEntityKind.AGENT, namespace.id, "designer")

            fun save(description: String) =
                mockMvc
                    .perform(
                        put("/api/agent-configs/$id")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""{"namespaceId":"${namespace.id}","name":"designer","modelName":"BIG","description":"$description"}"""),
                    ).andExpect(status().isOk)

            save("first")
            mockMvc.perform(post("/api/agent-configs/$id/discard-copy")).andExpect(status().isOk)
            // The form reads the agent again: the file, not the discarded copy that kept its id.
            mockMvc.perform(get("/api/agent-configs/$id")).andExpect(jsonPath("$.description").value("from the file"))
            save("second")
            val hash = hashOf("/api/agent-configs/$id/file-diff")
            mockMvc
                .perform(
                    post("/api/agent-configs/$id/write-to-file")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"expectedHash":"$hash"}"""),
                ).andExpect(jsonPath("$.copyDeleted").value(true))
            save("third")

            mockMvc.perform(get("/api/agent-configs/$id")).andExpect(jsonPath("$.description").value("third"))
        }

        "a namespace member can neither write a copy to its file nor discard it" {
            grant(PermissionRelation.MEMBER)

            mockMvc
                .perform(
                    post("/api/agent-configs/${agent.id}/write-to-file")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""{"expectedHash":"any"}"""),
                ).andExpect(status().isNotFound)
            mockMvc.perform(post("/api/agent-configs/${agent.id}/discard-copy")).andExpect(status().isNotFound)
            mockMvc.perform(get("/api/agent-configs/${agent.id}/file")).andExpect(status().isNotFound)
        }

        "a namespace admin downloads a copy as its file" {
            grant(PermissionRelation.ADMIN)

            mockMvc
                .perform(get("/api/agent-configs/${agent.id}/file"))
                .andExpect(status().isOk)
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"coday.yaml\""))
        }
    }
}
