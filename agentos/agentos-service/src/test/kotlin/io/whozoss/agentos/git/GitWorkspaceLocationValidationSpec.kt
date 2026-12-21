package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.git.core.GitRemoteUrlValidator
import io.whozoss.agentos.integrationConfig.InMemoryIntegrationConfigRepository
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigMergeStrategy
import io.whozoss.agentos.integrationConfig.IntegrationConfigScopePolicy
import io.whozoss.agentos.integrationConfig.IntegrationConfigServiceImpl
import io.whozoss.agentos.integrationConfig.IntegrationsProperties
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.ScopedAccessPolicy
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.beans.factory.ObjectProvider
import tools.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Where the workspaces live is validated when an association is **saved**, on both configuration
 * paths, and never when it is read: the filesystem check must not make a saved association unreadable.
 */
class GitWorkspaceLocationValidationSpec :
    StringSpec({

        val objectMapper = ObjectMapper()
        val token = "{{NAMESPACE_CONFIG_PATH}}"
        val namespaceId = UUID.randomUUID()
        val authSettingId = UUID.randomUUID()
        val temp = Files.createTempDirectory("git-locations-").toRealPath()

        fun clone(
            name: String,
            gitEntry: String? = ".git",
            asFile: Boolean = false,
        ): Path {
            val dir = Files.createDirectories(temp.resolve(name))
            when {
                gitEntry == null -> Unit
                asFile -> Files.writeString(dir.resolve(gitEntry), "gitdir: /elsewhere")
                else -> Files.createDirectories(dir.resolve(gitEntry))
            }
            return dir
        }

        val checkouts = mockk<RepositoryCheckoutService>()
        val provisioner = mockk<RepositoryCheckoutProvisioner>(relaxed = true)
        val availability = mockk<GitAvailability>()
        val namespaces = mockk<NamespaceService>()
        val workerEnabled = mockk<ObjectProvider<CaseWorkspaceWorker>> { every { getIfAvailable() } returns mockk() }
        val factory = GitRepositorySettingsFactory(GitRemoteUrlValidator(GitExecutionProperties()))
        val policy =
            GitRepositoryConfigPolicy(
                factory,
                checkouts,
                provisioner,
                availability,
                workerEnabled,
                GitWorkspaceLocationValidator(namespaces),
            )
        val service =
            IntegrationConfigServiceImpl(
                InMemoryIntegrationConfigRepository(),
                IntegrationConfigMergeStrategy(),
                listOf(policy),
                namespaceService = mockk(relaxed = true),
                scopePolicy = IntegrationConfigScopePolicy(IntegrationsProperties()),
                scopedAccessPolicy = ScopedAccessPolicy(mockk(relaxed = true)),
                connectionPolicies = io.whozoss.agentos.auth.ConnectionPolicyFixtures.none(),
            )

        fun namespace(configPath: String?) =
            every { namespaces.findById(namespaceId) } returns
                Namespace(metadata = EntityMetadata(id = namespaceId), name = "Test", configPath = configPath)

        beforeTest {
            clearMocks(provisioner, answers = false)
            every { checkouts.findByNamespaceId(any()) } returns null
            every { availability.isAvailable() } returns true
            namespace(null)
        }

        fun config(vararg locations: Pair<String, String>) =
            IntegrationConfig(
                namespaceId = namespaceId,
                name = "project-repository",
                integrationType = GitRepositoryIntegration.TYPE,
                parameters =
                    objectMapper.valueToTree(
                        mapOf(
                            GitRepositoryIntegration.PARAM_REPOSITORY_URL to "https://forge.example/org/project.git",
                            GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID to authSettingId.toString(),
                        ) + locations,
                    ),
            )

        fun rejected(config: IntegrationConfig): String {
            val message = shouldThrow<BadRequestException> { service.create(config) }.message.shouldNotBeNull()
            verify(exactly = 0) { provisioner.requestPreparation(any()) }
            return message
        }

        "an association without a Git root path is saved: the setting is optional" {
            service.create(config()).id.shouldNotBeNull()
        }

        "an absolute Git root holding a .git directory is accepted without a namespace config path" {
            val root = clone("absolute-ok")

            service.create(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString())).id.shouldNotBeNull()
        }

        "a .git file, as in a linked worktree, counts as a .git" {
            val root = clone("git-file", asFile = true)

            service.create(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString())).id.shouldNotBeNull()
        }

        "a relative Git root path is refused" {
            rejected(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to "some/repo")) shouldContain "absolute"
        }

        "a Git root without a .git is refused" {
            val root = clone("no-git", gitEntry = null)

            rejected(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString())) shouldContain ".git"
        }

        "a Git root that does not exist is refused" {
            rejected(
                config(
                    GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to temp.resolve("missing").toString(),
                ),
            ) shouldContain
                "does not exist"
        }

        "the token without a namespace config path is refused" {
            rejected(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to "$token/..")) shouldContain "no config path"
        }

        "the token resolves against the namespace config path, which may be the Git root itself" {
            val root = clone("token-ok")
            val configPath = Files.createDirectories(root.resolve(".agentos"))
            namespace(configPath.toString())

            service.create(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to "$token/..")).id.shouldNotBeNull()

            namespace(root.toString())
            service
                .update(
                    service
                        .findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE)!!
                        .copy(parameters = config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to token).parameters),
                ).id
                .shouldNotBeNull()
        }

        "a namespace config path outside the Git root is refused" {
            val root = clone("outside")
            namespace(temp.resolve("elsewhere").toString())

            rejected(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString())) shouldContain "must be inside the Git root"
        }

        "the filesystem root is refused as a Git root" {
            rejected(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to "/")) shouldContain "filesystem root"
        }

        "worktrees path inside the Git root is refused, and the default one is next to it" {
            val root = clone("nested")

            rejected(
                config(
                    GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString(),
                    GitRepositoryIntegration.PARAM_WORKTREES_PATH to root.resolve("worktrees").toString(),
                ),
            ) shouldContain "must not be inside the Git root"
        }

        "a relative worktrees path is refused" {
            val root = clone("relative-worktrees")

            rejected(
                config(
                    GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString(),
                    GitRepositoryIntegration.PARAM_WORKTREES_PATH to "worktrees",
                ),
            ) shouldContain "absolute"
        }

        "an explicit worktrees path outside the Git root is accepted" {
            val root = clone("worktrees-ok")

            service
                .create(
                    config(
                        GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString(),
                        GitRepositoryIntegration.PARAM_WORKTREES_PATH to temp.resolve("trees").toString(),
                    ),
                ).id
                .shouldNotBeNull()
        }

        "the dedicated namespace endpoint validates through the same policy" {
            val root = clone("dedicated-no-git", gitEntry = null)
            val checkoutStore = InMemoryRepositoryCheckoutService()
            val dedicatedPolicy =
                GitRepositoryConfigPolicy(
                    factory,
                    checkoutStore,
                    mockk(relaxed = true),
                    availability,
                    workerEnabled,
                    GitWorkspaceLocationValidator(namespaces),
                )
            val dedicatedService =
                IntegrationConfigServiceImpl(
                    InMemoryIntegrationConfigRepository(),
                    IntegrationConfigMergeStrategy(),
                    listOf(dedicatedPolicy),
                    namespaceService = mockk(relaxed = true),
                    scopePolicy = IntegrationConfigScopePolicy(IntegrationsProperties()),
                    scopedAccessPolicy = ScopedAccessPolicy(mockk(relaxed = true)),
                    connectionPolicies = io.whozoss.agentos.auth.ConnectionPolicyFixtures.none(),
                )
            val controller =
                NamespaceGitController(
                    dedicatedService,
                    GitRepositoryAssociationService(dedicatedService, factory),
                    checkoutStore,
                    objectMapper,
                    namespaces,
                    availability,
                )
            val request =
                NamespaceGitRequest(
                    repositoryUrl = "https://forge.example/org/project.git",
                    serviceAuthSettingId = authSettingId,
                    gitRootPath = root.toString(),
                )

            shouldThrow<BadRequestException> {
                controller.setAssociation(
                    namespaceId,
                    request,
                )
            }.message!! shouldContain ".git"
            dedicatedService.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) shouldBe null

            Files.createDirectories(root.resolve(".git"))
            val saved = controller.setAssociation(namespaceId, request)
            saved.gitRootPath shouldBe root.toString()
            saved.resolvedGitRootPath shouldBe root.toString()
            saved.resolvedWorktreesPath shouldBe "$root-worktrees"
        }

        "reading a saved association never touches the filesystem: it stays readable when the clone is gone" {
            val root = clone("vanishing")
            val saved = service.create(config(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to root.toString()))
            root.resolve(".git").toFile().deleteRecursively()
            root.toFile().deleteRecursively()

            val settings = GitRepositoryAssociationService(service, factory).findSettings(namespaceId)

            settings.shouldNotBeNull().gitRootPath shouldBe root.toString()
            settings.configId shouldBe saved.id
        }
    })
