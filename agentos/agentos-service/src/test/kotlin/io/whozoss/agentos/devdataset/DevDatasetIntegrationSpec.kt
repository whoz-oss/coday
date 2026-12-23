package io.whozoss.agentos.devdataset

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.memory.MemoryFileProvisioner
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentosdev.dataset.DevDataset
import io.whozoss.agentosdev.dataset.DevDatasetProperties
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.nio.file.Files
import java.util.UUID

/**
 * [DevDataset] on the real services and the embedded Neo4j.
 *
 * The auto-configuration stays off (no spec sets `agentos.dev-dataset.enabled`): the dataset is built here, directly, from
 * the services of the context, so that nothing of it can reach another spec. The database is shared with the other specs
 * of the run, so every test starts by removing what a previous one created ([reset]) and the spec removes it at the end.
 *
 * The exchange root is a directory of the build: the namespace memory file is written there, not in the home of the
 * developer who runs the tests.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(properties = ["agentos.exchange.mount-root=build/test-exchange-dev-dataset"])
class DevDatasetIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var namespaceService: NamespaceService

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var userService: UserService

    @Autowired lateinit var agentConfigService: AgentConfigService

    @Autowired lateinit var memoryFileProvisioner: MemoryFileProvisioner

    private val repoDir = Files.createTempDirectory("dev-dataset-repo").toFile()

    /** The OS user of a real run: the bootstrap is off in tests, so the spec creates one. */
    private val admin: User by lazy {
        val externalId = "dev-dataset-${UUID.randomUUID()}"
        userService.create(User(metadata = EntityMetadata(), externalId = externalId, email = "", isAdmin = false))
    }

    private fun dataset(repoPath: String = repoDir.path) =
        DevDataset(
            properties = DevDatasetProperties(enabled = true, repoPath = repoPath),
            namespaceService = namespaceService,
            permissionService = permissionService,
            userService = userService,
            memoryFileProvisioner = memoryFileProvisioner,
            adminExternalId = admin.externalId,
        )

    private fun codayNamespace() = namespaceService.findByExternalId(DevDataset.CODAY_EXTERNAL_ID)

    private fun reset() {
        codayNamespace()?.let { namespaceService.delete(it.id) }
    }

    private fun adminRelation(namespaceId: UUID) =
        permissionService.listRelationsForUsers(
            EntityType.NAMESPACE,
            namespaceId.toString(),
            listOf(admin.id.toString()),
        )[admin.id.toString()]

    init {
        afterSpec { reset() }

        "the first apply creates the Coday namespace on the repository, with Archay as default agent" {
            reset()

            dataset().apply()

            val namespace = codayNamespace().shouldNotBeNull()
            namespace.name shouldBe "Coday"
            namespace.configPath shouldBe repoDir.path
            namespace.defaultAgentName shouldBe "Archay"
        }

        "the OS user is granted ADMIN on it" {
            reset()

            dataset().apply()

            adminRelation(codayNamespace().shouldNotBeNull().id) shouldBe PermissionRelation.ADMIN
        }

        "the agents of the repository files are offered in the namespace" {
            reset()
            repoDir.resolve("agents").mkdirs()
            repoDir.resolve("agents/DevDatasetProbe.yaml").writeText("name: DevDatasetProbe\nmodelName: BIG\n")

            dataset().apply()

            agentConfigService.findByNamespace(codayNamespace().shouldNotBeNull().id).map { it.name } shouldContain "DevDatasetProbe"
        }

        "a second apply changes nothing" {
            reset()
            dataset().apply()
            val first = codayNamespace().shouldNotBeNull()

            dataset(repoPath = repoDir.resolve("elsewhere").path).apply()

            val second = codayNamespace().shouldNotBeNull()
            second.id shouldBe first.id
            second.configPath shouldBe first.configPath
            namespaceService.findAll().count { it.externalId == DevDataset.CODAY_EXTERNAL_ID } shouldBe 1
            adminRelation(second.id) shouldBe PermissionRelation.ADMIN
        }

        "a namespace the developer renamed keeps its name" {
            reset()
            dataset().apply()
            val created = codayNamespace().shouldNotBeNull()
            namespaceService.update(created.copy(name = "My Coday"))

            dataset().apply()

            codayNamespace().shouldNotBeNull().name shouldBe "My Coday"
        }

        "a blank repository path skips the namespace" {
            reset()

            dataset(repoPath = " ").apply()

            codayNamespace().shouldBeNull()
        }

        "a relative repository path is refused, nothing is created" {
            reset()

            runCatching { dataset(repoPath = "relative/path").apply() }.isFailure shouldBe true

            codayNamespace().shouldBeNull()
        }
    }
}
