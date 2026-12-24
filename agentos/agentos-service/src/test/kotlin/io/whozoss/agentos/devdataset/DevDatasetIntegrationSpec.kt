package io.whozoss.agentos.devdataset

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.bootstrap.BootstrapService
import io.whozoss.agentos.memory.MemoryFileProvisioner
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentosdev.dataset.DevDataset
import io.whozoss.agentosdev.dataset.DevDatasetException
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
 * of the run, so every test starts by removing what a previous one created ([reset]) and the spec removes it at the end:
 * the platform models in particular would otherwise take part in the model resolution of every other spec.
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

    @Autowired lateinit var aiProviderService: AiProviderService

    @Autowired lateinit var aiModelService: AiModelService

    private val repoDir = Files.createTempDirectory("dev-dataset-repo").toFile()

    /** The OS user of a real run: the bootstrap is off in tests, so the spec creates one. */
    private val admin: User by lazy {
        val externalId = "dev-dataset-${UUID.randomUUID()}"
        userService.create(User(metadata = EntityMetadata(), externalId = externalId, email = "", isAdmin = false))
    }

    /** Says who the first admin is, like the real bootstrap does ([BootstrapService.adminExternalId]). */
    private val bootstrap: BootstrapService by lazy {
        mockk<BootstrapService> { every { adminExternalId() } returns admin.externalId }
    }

    private fun dataset(
        repoPath: String = repoDir.path,
        requestyApiKey: String = DUMMY_KEY,
        namespaces: NamespaceService = namespaceService,
        providers: AiProviderService = aiProviderService,
        users: UserService = userService,
        bootstrapService: BootstrapService? = bootstrap,
    ) = DevDataset(
        properties = DevDatasetProperties(enabled = true, repoPath = repoPath, requestyApiKey = requestyApiKey),
        namespaceService = namespaces,
        permissionService = permissionService,
        userService = users,
        memoryFileProvisioner = memoryFileProvisioner,
        aiProviderService = providers,
        aiModelService = aiModelService,
        bootstrapService = bootstrapService,
    )

    private fun codayNamespace() = namespaceService.findByExternalId(DevDataset.CODAY_EXTERNAL_ID)

    private fun requesty() = aiProviderService.findByTriple(null, null, DevDataset.REQUESTY_NAME)

    private fun requestyModels() = requesty()?.let { aiModelService.findByParent(it.id) }.orEmpty()

    private fun reset() {
        codayNamespace()?.let { namespaceService.delete(it.id) }
        requesty()?.let {
            aiModelService.deleteByParent(it.id)
            aiProviderService.delete(it.id)
        }
    }

    private fun adminRelation(namespaceId: UUID) =
        permissionService.listRelationsForUsers(
            EntityType.NAMESPACE,
            namespaceId.toString(),
            listOf(admin.id.toString()),
        )[admin.id.toString()]

    /** The stored email of the admin user, read back (the node trims and lowercases it). */
    private fun adminEmail() = userService.findByExternalId(admin.externalId).shouldNotBeNull().email

    /** Puts the admin user back in a known state: the spec shares one user, and the email tests change it. */
    private fun setAdminEmail(email: String) {
        userService.update(userService.findByExternalId(admin.externalId).shouldNotBeNull().copy(email = email))
    }

    init {
        afterSpec {
            reset()
            // What the spec created and nobody else cleans: its temp repository and its user (soft-deleted).
            repoDir.deleteRecursively()
            runCatching { admin }.onSuccess { userService.delete(it.id) }
        }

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

            repoDir.resolve("elsewhere").mkdirs()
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

        listOf(
            "missing" to "",
            "blank" to " \t",
            "relative" to "relative/path",
            "nonexistent" to repoDir.resolve("nope").path,
            "invalid" to "private-repo\u0000path",
            "regular file" to repoDir.resolve("not-a-directory").apply { writeText("probe") }.path,
        ).forEach { (description, path) ->
            "a $description repository path fails only the namespace, the independent pieces still apply" {
                reset()
                setAdminEmail("")

                val failure = runCatching { dataset(repoPath = path).apply() }.exceptionOrNull()

                failure.shouldBeInstanceOf<DevDatasetException>().pieces shouldBe listOf("namespace")
                failure.message shouldBe "dev dataset pieces failed: namespace"
                codayNamespace().shouldBeNull()
                adminEmail() shouldBe DevDataset.ADMIN_EMAIL
                requesty().shouldNotBeNull()
                requestyModels().map { it.alias }.toSet() shouldBe setOf("BIG", "SMALL", "default")
            }
        }

        "a failing namespace does not hide the provider: both are tried, and the failure names the piece" {
            reset()
            val broken = mockk<NamespaceService> { every { findByExternalId(any()) } throws IllegalStateException("store down") }

            val failure = runCatching { dataset(namespaces = broken).apply() }.exceptionOrNull()

            failure.shouldBeInstanceOf<DevDatasetException>().pieces shouldBe listOf("namespace")
            requesty().shouldNotBeNull()
            requestyModels().map { it.alias }.toSet() shouldBe setOf("BIG", "SMALL", "default")
        }

        "a failing provider does not hide the namespace" {
            reset()
            val broken = mockk<AiProviderService> { every { findByTriple(any(), any(), any()) } throws IllegalStateException("store down") }

            val failure = runCatching { dataset(providers = broken).apply() }.exceptionOrNull()

            failure.shouldBeInstanceOf<DevDatasetException>().pieces shouldBe listOf("requesty provider and models")
            codayNamespace().shouldNotBeNull()
        }

        "without a bootstrap the namespace is created and nobody is granted" {
            reset()

            dataset(bootstrapService = null).apply()

            adminRelation(codayNamespace().shouldNotBeNull().id).shouldBeNull()
        }

        // -- the platform provider and its models ---------------------------------------------------------------

        "the first apply creates the platform provider requesty and its 3 models" {
            reset()

            dataset().apply()

            val provider = requesty().shouldNotBeNull()
            provider.namespaceId.shouldBeNull()
            provider.userId.shouldBeNull()
            provider.apiType shouldBe AiApiType.OpenAI
            provider.baseUrl shouldBe "https://router.eu.requesty.ai"
            provider.apiKey shouldBe DUMMY_KEY
            val models = requestyModels().associateBy { it.alias }
            models.keys shouldBe setOf("BIG", "SMALL", "default")
            models.getValue("BIG").apiModelName shouldBe "policy/claude-sonnet"
            models.getValue("BIG").contextWindow shouldBe 1_000_000L
            models.getValue("SMALL").apiModelName shouldBe "policy/claude-haiku"
            models.getValue("SMALL").contextWindow shouldBe 200_000L
            models.getValue("default").apiModelName shouldBe "policy/claude-haiku"
            models.getValue("default").contextWindow shouldBe 200_000L
            models.values.forEach {
                it.namespaceId.shouldBeNull()
                it.userId.shouldBeNull()
                it.pricing.shouldNotBeNull()
            }
        }

        "the models resolve for the Coday namespace, by their alias" {
            reset()

            dataset().apply()

            val namespaceId = codayNamespace().shouldNotBeNull().id
            aiModelService.findAiModel(namespaceId, "BIG").shouldNotBeNull().apiModelName shouldBe "policy/claude-sonnet"
            aiModelService.findAiModel(namespaceId, "SMALL").shouldNotBeNull().apiModelName shouldBe "policy/claude-haiku"
            aiModelService.findAiModel(namespaceId).shouldNotBeNull().alias shouldBe "default"
        }

        "a second apply creates no second provider nor model, and keeps their ids" {
            reset()
            dataset().apply()
            val provider = requesty().shouldNotBeNull()
            val modelIds = requestyModels().map { it.id }.toSet()

            dataset().apply()

            requesty().shouldNotBeNull().id shouldBe provider.id
            aiProviderService.findPlatformLevel().count { it.name == DevDataset.REQUESTY_NAME } shouldBe 1
            requestyModels().map { it.id }.toSet() shouldBe modelIds
        }

        "a provider or a model the developer changed is left untouched" {
            reset()
            dataset().apply()
            val provider = requesty().shouldNotBeNull()
            aiProviderService.update(provider.copy(baseUrl = "https://my-gateway.example", apiKey = "my-own-key"))
            val big = requestyModels().single { it.alias == "BIG" }
            aiModelService.update(big.copy(apiModelName = "policy/my-sonnet", priority = 99))

            dataset().apply()

            requesty().shouldNotBeNull().baseUrl shouldBe "https://my-gateway.example"
            requesty().shouldNotBeNull().apiKey shouldBe "my-own-key"
            requestyModels().single { it.alias == "BIG" }.apiModelName shouldBe "policy/my-sonnet"
            requestyModels().single { it.alias == "BIG" }.priority shouldBe 99
        }

        // -- the email of the admin user ------------------------------------------------------------------------

        "a blank email of the admin user is set to the placeholder, the other fields are kept" {
            reset()
            setAdminEmail("")
            val before = userService.findByExternalId(admin.externalId).shouldNotBeNull()

            dataset().apply()

            val after = userService.findByExternalId(admin.externalId).shouldNotBeNull()
            after.email shouldBe DevDataset.ADMIN_EMAIL
            after.copy(email = "") shouldBe before.copy(email = "")
        }

        "the placeholder is a reserved example.com address, nobody's" {
            DevDataset.ADMIN_EMAIL.endsWith("@example.com") shouldBe true
        }

        "an email the user already has is left untouched" {
            reset()
            setAdminEmail("Real.Dev@Whoz.com")

            dataset().apply()

            // The node stores it trimmed and lowercased: that, and not the placeholder.
            adminEmail() shouldBe "real.dev@whoz.com"
        }

        "a second apply changes nothing, and does not give back an email the user changed" {
            reset()
            setAdminEmail("")
            dataset().apply()
            adminEmail() shouldBe DevDataset.ADMIN_EMAIL

            dataset().apply()
            adminEmail() shouldBe DevDataset.ADMIN_EMAIL

            setAdminEmail("mine@whoz.com")
            dataset().apply()
            adminEmail() shouldBe "mine@whoz.com"
        }

        "without a bootstrap no email is set, and the other pieces still run" {
            reset()
            setAdminEmail("")

            dataset(bootstrapService = null).apply()

            adminEmail() shouldBe ""
            codayNamespace().shouldNotBeNull()
            requesty().shouldNotBeNull()
        }

        "a failing user service does not hide the namespace nor the provider: the failure names the piece" {
            reset()
            val broken =
                mockk<UserService> {
                    every { findByExternalId(any()) } throws IllegalStateException("store down")
                }

            val failure = runCatching { dataset(users = broken).apply() }.exceptionOrNull()

            // The namespace piece reads the user too (its admin grant), so both of those pieces fail; the provider does not.
            failure.shouldBeInstanceOf<DevDatasetException>().pieces shouldBe listOf("namespace", "admin email")
            requesty().shouldNotBeNull()
        }

        "a model that was deleted is created again, the others are kept" {
            reset()
            dataset().apply()
            val kept = requestyModels().single { it.alias == "SMALL" }
            aiModelService.delete(requestyModels().single { it.alias == "BIG" }.id)

            dataset().apply()

            requestyModels().map { it.alias }.toSet() shouldBe setOf("BIG", "SMALL", "default")
            requestyModels().single { it.alias == "SMALL" }.id shouldBe kept.id
        }

        "a blank key skips the provider and the models, not the namespace" {
            reset()

            dataset(requestyApiKey = " ").apply()

            requesty().shouldBeNull()
            codayNamespace().shouldNotBeNull()
        }

        "the key never appears in the text of the properties" {
            DevDatasetProperties(requestyApiKey = DUMMY_KEY).toString() shouldNotContain DUMMY_KEY
        }
    }

    private companion object {
        const val DUMMY_KEY = "dummy-not-a-key-1234"
    }
}
