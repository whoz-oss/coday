package io.whozoss.agentos.git

import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.nio.file.Files
import java.util.UUID

class GitToolsRunIntegrationSpec :
    StringSpec({
        val mapper = jacksonObjectMapper()
        val namespaceId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val root = Case(namespaceId = namespaceId, title = "Root")
        val child = Case(namespaceId = namespaceId, title = "Child", parentCaseId = root.id)
        val ordinary = Case(namespaceId = namespaceId, title = "Ordinary")
        val storage =
            ExchangeStorageService(
                ExchangeStorageConfigProperties(mountRoot = Files.createTempDirectory("git-tools-run-").toString()),
                listOf(GitMetadataEntries()),
            )
        val repository =
            mockk<CaseRepository> {
                every { findByIds(any(), any()) } answers { firstArg<Collection<UUID>>().mapNotNull { listOf(root, child, ordinary).find { case -> case.id == it } } }
            }
        val bindings = InMemoryCaseResourceBindingService()
        val permissions = mockk<PermissionService>()
        val users = mockk<UserService>()
        // The creator of the family's root case, who is not the user running the steps below.
        val initiator = User(externalId = "ada@example.com", email = "ada.lovelace@example.com", firstname = "Ada", lastname = "Lovelace")
        every { users.findById(any()) } returns null
        every { users.findById(initiator.id) } returns initiator
        val integration =
            GitToolsRunIntegration(
                CaseWorkspaceResolver(repository, bindings, storage),
                CaseWorkspaceAccess(permissions),
                storage,
                users,
            )
        val settings =
            GitRepositorySettings(
                configId = UUID.randomUUID(),
                namespaceId = namespaceId,
                repositoryUrl = "https://forge.example/org/project.git",
                mainBranch = "develop",
                serviceAuthSettingId = UUID.randomUUID(),
                autoWorktreeForRootCases = true,
                setupCommand = null,
            )
        val binding =
            bindings.create(
                CaseResourceBinding(
                    metadata = EntityMetadata(createdBy = initiator.id.toString()),
                    rootCaseId = root.id,
                    namespaceId = namespaceId,
                    integrationConfigId = settings.configId,
                    status = CaseResourceStatus.READY,
                    settings = settings,
                ),
            )

        fun config(
            type: String,
            parameters: String = "{}",
        ) = IntegrationConfig(
            namespaceId = namespaceId,
            userId = null,
            name = type.lowercase(),
            integrationType = type,
            authSettingName = "github",
            parameters = mapper.readTree(parameters),
        )

        fun context(caseId: UUID?) = AgentExecutionContext(namespaceId = namespaceId, caseId = caseId, userId = userId)

        /** Case WRITE is asked on the ROOT case that owns the workspace, never on the sub-case the run belongs to. */
        fun mayWriteRoot(allowed: Boolean) {
            every { permissions.hasPermission(userId.toString(), EntityType.CASE, root.id.toString(), Action.WRITE) } returns allowed
        }

        "a legacy workspace gives its tools repo/ in the exchange of the ROOT case, and the Git context recorded when it was equipped" {
            mayWriteRoot(true)
            val saved = config("GIT", """{"workingDirectory":"/elsewhere","gitDir":"/elsewhere/.git","repositoryUrl":"https://other.example/x.git"}""")

            val effective = integration.customize(listOf(saved), context(child.id)).single()

            val common = storage.namespaceGitDirectory(namespaceId).toAbsolutePath().normalize()
            val expected =
                mapOf(
                    "workingDirectory" to storage.caseRoot(namespaceId, root.id, root.metadata.created).resolve("repo").toAbsolutePath().normalize().toString(),
                    "gitDir" to common.resolve("worktrees").resolve(root.id.toString()).toString(),
                    "commonGitDir" to common.toString(),
                    "repositoryUrl" to "https://forge.example/org/project.git",
                    "mainBranch" to "develop",
                )
            expected.forEach { (key, value) -> effective.parameters!![key].asText() shouldBe value }
            effective.authSettingName shouldBe "github"
            saved.parameters!!["gitDir"].asText() shouldBe "/elsewhere/.git"
            verify { permissions.hasPermission(userId.toString(), EntityType.CASE, root.id.toString(), Action.WRITE) }
            // The sub-case itself is never asked: delegation neither grants nor requires rights on it here.
            verify(exactly = 0) { permissions.hasPermission(any(), EntityType.CASE, child.id.toString(), any()) }
        }

        "the injected author is the creator of the root case, not the user running the step, and a saved author never stands for it" {
            mayWriteRoot(true)
            val saved = config("GIT", """{"commitAuthorName":"Mallory","commitAuthorEmail":"mallory@example.com"}""")

            val effective = integration.customize(listOf(saved), context(child.id)).single()

            userId shouldNotBe initiator.id
            effective.parameters!!["commitAuthorName"].asText() shouldBe "Ada Lovelace"
            effective.parameters!!["commitAuthorEmail"].asText() shouldBe "ada.lovelace@example.com"
            saved.parameters!!["commitAuthorName"].asText() shouldBe "Mallory"
        }

        "the initiator falls back to the external id when it is an address, and is absent when nothing usable is known" {
            mayWriteRoot(true)
            val saved = config("GIT", """{"commitAuthorName":"Mallory","commitAuthorEmail":"mallory@example.com"}""")
            fun authorOf(): Pair<String?, String?> =
                integration.customize(listOf(saved), context(child.id)).single().parameters!!
                    .let { it["commitAuthorName"]?.asText() to it["commitAuthorEmail"]?.asText() }

            every { users.findById(initiator.id) } returns initiator.copy(email = "")
            authorOf() shouldBe ("Ada Lovelace" to "ada@example.com")

            every { users.findById(initiator.id) } returns initiator.copy(email = "", externalId = "ada")
            authorOf() shouldBe (null to null)

            every { users.findById(initiator.id) } returns null
            authorOf() shouldBe (null to null)

            every { users.findById(initiator.id) } returns initiator
            val current = bindings.findByRootCaseId(root.id)!!
            val withoutCreator = bindings.update(current.copy(metadata = current.metadata.copy(createdBy = null)))
            try {
                authorOf() shouldBe (null to null)
            } finally {
                bindings.update(withoutCreator.copy(metadata = withoutCreator.metadata.copy(createdBy = binding.metadata.createdBy)))
            }
        }

        "a binding that froze a worktree path gets it as the working directory, wherever the exchange is" {
            mayWriteRoot(true)
            val frozen = Files.createTempDirectory("git-tools-worktrees-").resolve(root.id.toString()).toAbsolutePath().normalize().toString()
            val relocated = bindings.update(binding.copy(worktreePath = frozen))
            try {
                val effective = integration.customize(listOf(config("GIT")), context(child.id)).single()

                effective.parameters!!["workingDirectory"].asText() shouldBe frozen
                // The administrative directory is still pinned from the binding, never read from the worktree.
                val common = storage.namespaceGitDirectory(namespaceId).toAbsolutePath().normalize()
                effective.parameters!!["gitDir"].asText() shouldBe common.resolve("worktrees").resolve(root.id.toString()).toString()
            } finally {
                bindings.update(relocated.copy(worktreePath = null))
            }
        }

        "a user who may write the sub-case but not the root gets no Git tool: delegation does not confer rights" {
            val bash = config("BASH", """{"workingDirectory":"/srv/project"}""")
            val git = listOf(config("GIT"), bash)
            // Writing the sub-case is worth nothing here.
            every { permissions.hasPermission(userId.toString(), EntityType.CASE, child.id.toString(), Action.WRITE) } returns true

            mayWriteRoot(false)
            integration.customize(git, context(child.id)) shouldBe listOf(bash)
        }

        "a user who may write the root keeps the Git tools from a sub-case, and a run without a user gets none" {
            val bash = config("BASH", """{"workingDirectory":"/srv/project"}""")
            val git = listOf(config("GIT"), bash)

            mayWriteRoot(true)
            integration.customize(git, context(child.id)).map { it.integrationType } shouldBe listOf("GIT", "BASH")
            integration.customize(git, AgentExecutionContext(namespaceId = namespaceId, caseId = child.id, userId = null)) shouldBe listOf(bash)
        }

        "in an equipped family Git tools exist only when the settings were recorded" {
            val bash = config("BASH", """{"workingDirectory":"/srv/project"}""")
            val git = listOf(config("GIT"), bash)

            mayWriteRoot(true)
            val withoutSettings = bindings.update(binding.copy(settings = null))
            try {
                integration.customize(git, context(child.id)) shouldBe listOf(bash)
            } finally {
                bindings.update(withoutSettings.copy(settings = binding.settings))
            }
        }

        "a workspace not ready is refused loudly, so the Git customizer keeps the older answer" {
            mayWriteRoot(true)
            val preparing = bindings.update(binding.copy(status = CaseResourceStatus.PREPARING))
            try {
                shouldThrow<ConflictException> { integration.customize(listOf(config("GIT")), context(child.id)) }
            } finally {
                bindings.update(preparing.copy(status = CaseResourceStatus.READY))
            }
        }

        "outside an equipped family a GIT integration reaches the run as configured" {
            val bash = config("BASH", """{"workingDirectory":"/srv/project"}""")
            val git = listOf(config("GIT", """{"workingDirectory":"/srv/repository"}"""), bash)

            mayWriteRoot(true)
            integration.customize(git, context(null)) shouldBe git
            integration.customize(git, context(ordinary.id)) shouldBe git
        }
    })
