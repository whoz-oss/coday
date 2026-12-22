package io.whozoss.agentos.git

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.integrationConfig.DefaultNamespaceConfigPathResolver
import io.whozoss.agentos.integrationConfig.NamespaceConfigPathResolution
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * What `{{NAMESPACE_CONFIG_PATH}}` stands for on a run of an equipped family.
 *
 * The four rows of the table of [CaseWorkspaceConfigPathResolver], plus the empty and the non-empty
 * location of the configuration in the repository, a permission refused, and a preview with no case.
 * The one rule that matters most: when the worktree cannot serve the token, the answer is *nothing*, never
 * the main clone.
 */
class CaseWorkspaceConfigPathResolverSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val namespaceConfigPath = "/Users/x/coday/.agentos"

        class Fixture(
            val resolver: CaseWorkspaceConfigPathResolver,
            val storage: ExchangeStorageService,
            val bindings: InMemoryWorkEnvironmentService,
            val permissions: PermissionService,
            val root: Case,
            val child: Case,
        )

        fun fixture(namespaceConfig: String? = namespaceConfigPath): Fixture {
            val storage =
                ExchangeStorageService(
                    ExchangeStorageConfigProperties(mountRoot = Files.createTempDirectory("config-path-").toString()),
                    listOf(GitMetadataEntries()),
                )
            // Both cases point at the environment [equip] creates, which takes the id of the root. Until it exists,
            // the id names nothing and they resolve no workspace, which is what an ordinary case does.
            val rootId = UUID.randomUUID()
            val root = Case(metadata = EntityMetadata(id = rootId), namespaceId = namespaceId, title = "Root", environmentId = rootId)
            val child = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "Child", parentCaseId = root.id, environmentId = rootId)
            val cases =
                mockk<CaseRepository> {
                    every { findByIds(any(), any()) } answers
                        { listOf(root, child).filter { it.id in firstArg<Collection<UUID>>() } }
                }
            val bindings = InMemoryWorkEnvironmentService()
            val permissions = mockk<PermissionService>()
            val namespaces =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns
                        Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", configPath = namespaceConfig)
                }
            val resolver =
                CaseWorkspaceConfigPathResolver(
                    CaseWorkspaceResolver(cases, bindings, storage),
                    CaseWorkspaceAccess(permissions),
                    DefaultNamespaceConfigPathResolver(namespaces),
                )
            return Fixture(resolver, storage, bindings, permissions, root, child)
        }

        fun Fixture.mayWriteRoot(allowed: Boolean) {
            every { permissions.hasPermission(userId.toString(), EntityType.CASE, root.id.toString(), Action.WRITE) } returns allowed
        }

        fun Fixture.context(
            of: Case? = child,
            user: UUID? = userId,
        ) = AgentExecutionContext(namespaceId = namespaceId, caseId = of?.id, userId = user)

        fun Fixture.equip(
            status: CaseResourceStatus = CaseResourceStatus.READY,
            worktree: Path? = null,
            configPathInRepository: String? = null,
        ) = bindings.create(
            WorkEnvironment(
                metadata = EntityMetadata(id = root.id),
                createdForCaseId = root.id,
                namespaceId = namespaceId,
                integrationConfigId = UUID.randomUUID(),
                status = status,
                worktreePath = worktree?.toString(),
                configPathInRepository = configPathInRepository,
            ),
        )

        fun newWorktree(): Path =
            Files.createDirectories(Files.createTempDirectory("config-path-worktrees-").resolve(UUID.randomUUID().toString()))

        // --- the family has no workspace: the namespace's configPath, as before ---

        "a run with no case, as a definition preview or a listing, gets the namespace config path" {
            val f = fixture()

            f.resolver.resolve(f.context(of = null)) shouldBe NamespaceConfigPathResolution.Resolved(namespaceConfigPath)
        }

        "a case of an environment that does not exist gets the namespace config path" {
            val f = fixture()

            f.resolver.resolve(f.context()) shouldBe NamespaceConfigPathResolution.Resolved(namespaceConfigPath)
        }

        // --- row 2: ready, directory on disk, Case WRITE on the root ---

        "a ready worktree gives the token its own location of the configuration, from a sub-case" {
            val f = fixture()
            val worktree = newWorktree()
            f.equip(worktree = worktree, configPathInRepository = ".agentos")
            f.mayWriteRoot(true)

            f.resolver.resolve(f.context()) shouldBe NamespaceConfigPathResolution.Resolved("$worktree/.agentos")
            // The permission asked is on the ROOT, never on the sub-case the run belongs to.
            verify(exactly = 0) { f.permissions.hasPermission(any(), EntityType.CASE, f.child.id.toString(), any()) }
        }

        "an empty location of the configuration in the repository is the worktree itself, joined and not normalized" {
            val f = fixture()
            val worktree = newWorktree()
            f.equip(worktree = worktree, configPathInRepository = "")
            f.mayWriteRoot(true)

            f.resolver.resolve(f.context(of = f.root)) shouldBe NamespaceConfigPathResolution.Resolved(worktree.toString())
        }

        "a nested location of the configuration is joined as written" {
            val f = fixture()
            val worktree = newWorktree()
            f.equip(worktree = worktree, configPathInRepository = "agents/team/../conf")
            f.mayWriteRoot(true)

            f.resolver.resolve(f.context()) shouldBe NamespaceConfigPathResolution.Resolved("$worktree/agents/team/../conf")
        }

        // --- row 3: nothing, and never the main clone ---

        "a workspace not ready gives nothing, never the namespace clone" {
            CaseResourceStatus.entries.filter { it != CaseResourceStatus.READY }.forEach { status ->
                val f = fixture()
                f.equip(status = status, worktree = newWorktree(), configPathInRepository = ".agentos")
                f.mayWriteRoot(true)

                val answer = f.resolver.resolve(f.context())

                answer.shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
                (answer as NamespaceConfigPathResolution.Unavailable).reason shouldContain "workspace"
            }
        }

        "a worktree directory missing on disk gives nothing, never the namespace clone" {
            val f = fixture()
            f.equip(worktree = Files.createTempDirectory("gone-").resolve("missing"), configPathInRepository = ".agentos")
            f.mayWriteRoot(true)

            val answer = f.resolver.resolve(f.context())

            answer.shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
            (answer as NamespaceConfigPathResolution.Unavailable).reason shouldContain "does not exist"
        }

        "a user who may write the sub-case but not the root gets nothing: delegation does not confer rights" {
            val f = fixture()
            f.equip(worktree = newWorktree(), configPathInRepository = ".agentos")
            every { f.permissions.hasPermission(userId.toString(), EntityType.CASE, f.child.id.toString(), Action.WRITE) } returns true
            f.mayWriteRoot(false)

            f.resolver.resolve(f.context()).shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
        }

        "a run with no user gets nothing" {
            val f = fixture()
            f.equip(worktree = newWorktree(), configPathInRepository = ".agentos")

            f.resolver.resolve(f.context(user = null)).shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
        }

        "a new workspace allocated for a namespace with no config path gives nothing" {
            val f = fixture(namespaceConfig = null)
            f.equip(worktree = newWorktree(), configPathInRepository = null)
            f.mayWriteRoot(true)

            val answer = f.resolver.resolve(f.context())

            answer.shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
            (answer as NamespaceConfigPathResolution.Unavailable).reason shouldContain "no config path"
        }

        // --- row 4: legacy bindings (no frozen worktree path) ---

        "a legacy workspace that froze a location serves repo/ of the ROOT case exchange at that location" {
            val f = fixture()
            f.equip(worktree = null, configPathInRepository = ".agentos")
            val legacyWorktree =
                f.storage
                    .caseRoot(
                        namespaceId,
                        f.root.id,
                        f.root.metadata.created,
                    ).resolve("repo")
                    .toAbsolutePath()
                    .normalize()
            Files.createDirectories(legacyWorktree)
            f.mayWriteRoot(true)

            // From the sub-case too: its own exchange is another directory, the worktree is the root's.
            f.resolver.resolve(f.context()) shouldBe NamespaceConfigPathResolution.Resolved("$legacyWorktree/.agentos")
            f.resolver.resolve(f.context(of = f.root)) shouldBe NamespaceConfigPathResolution.Resolved("$legacyWorktree/.agentos")
        }

        "a legacy workspace that froze no location keeps the historic meaning: the namespace config path" {
            val f = fixture()
            f.equip(worktree = null, configPathInRepository = null)
            // No permission is asked: nothing of the worktree is served.

            f.resolver.resolve(f.context()) shouldBe NamespaceConfigPathResolution.Resolved(namespaceConfigPath)
        }

        "a legacy workspace with a location still refuses a user who may not write the root, and a missing directory" {
            val f = fixture()
            f.equip(worktree = null, configPathInRepository = "")
            f.mayWriteRoot(false)
            f.resolver.resolve(f.context()).shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()

            f.mayWriteRoot(true)
            // repo/ was never created in the temp exchange.
            f.resolver.resolve(f.context()).shouldBeInstanceOf<NamespaceConfigPathResolution.Unavailable>()
        }

        // --- laziness ---

        "nothing is read until a resolution is asked for" {
            val cases = mockk<CaseRepository>()
            val bindings = mockk<WorkEnvironmentService>()
            val namespaces = mockk<NamespaceService>()
            val storage = mockk<ExchangeStorageService>()

            CaseWorkspaceConfigPathResolver(
                CaseWorkspaceResolver(cases, bindings, storage),
                CaseWorkspaceAccess(mockk()),
                DefaultNamespaceConfigPathResolver(namespaces),
            )

            // Unmocked collaborators would have thrown on any call.
            verify { cases wasNot io.mockk.Called }
            verify { bindings wasNot io.mockk.Called }
            verify { namespaces wasNot io.mockk.Called }
        }
    })
