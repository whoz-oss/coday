package io.whozoss.agentos.git

import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.authSetting.BearerTokenAuthSetting
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.core.GitCommandRunner
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.writeText

/**
 * Real repositories and a worktree provisioner over them, shared by the specs that prepare and
 * clean up case workspaces. Each [fixture] is a fresh namespace in a fresh Exchange mount.
 */
object GitWorktreeTestKit {
    val gitProperties = GitExecutionProperties(allowedRemoteProtocols = setOf("https", "file"))
    val runner = GitCommandRunner(gitProperties)

    fun rawGit(
        directory: Path,
        vararg args: String,
    ): String {
        val process =
            ProcessBuilder(listOf("git", *args))
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .also {
                    it.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    it.environment()["GIT_CONFIG_SYSTEM"] = "/dev/null"
                }.start()
        val out = process.inputStream.bufferedReader().readText()
        process.waitFor(60, TimeUnit.SECONDS)
        return out
    }

    fun originRepository(): Path {
        val root = Files.createTempDirectory("agentos-origin-")
        rawGit(root, "init", "--quiet", "--initial-branch=main")
        rawGit(root, "config", "user.email", "ci@example.com")
        rawGit(root, "config", "user.name", "CI")
        rawGit(root, "config", "commit.gpgsign", "false")
        root.resolve("README.md").writeText("v1\n")
        rawGit(root, "add", "-A")
        rawGit(root, "commit", "--quiet", "-m", "base")
        return root
    }

    fun advanceOrigin(origin: Path) {
        origin.resolve("README.md").writeText("v2\n")
        rawGit(origin, "add", "-A")
        rawGit(origin, "commit", "--quiet", "-m", "advance")
    }

    class Fixture(
        val storage: ExchangeStorageService,
        val provisioner: CaseWorktreeProvisioner,
        val environments: InMemoryWorkEnvironmentService,
        val namespaceId: UUID,
    )

    /**
     * The environments of each fixture's provisioner, which say which layout a case uses. Weak, so a fixture's
     * entry never outlives it.
     */
    private val fixtureEnvironments = Collections.synchronizedMap(WeakHashMap<CaseWorktreeProvisioner, WorkEnvironmentService>())

    /**
     * Where the worktree of [rootCase] is, as its environment says: the frozen path of a new-layout environment,
     * `repo/` in the case Exchange otherwise (also when the case has no environment yet). Lets the specs ask after
     * preparing an environment without spelling the layout out, whichever one it uses.
     */
    fun CaseWorktreeProvisioner.worktreePath(rootCase: Case): Path {
        val environments = checkNotNull(fixtureEnvironments[this]) { "Not a provisioner built by GitWorktreeTestKit.fixture()" }
        val environment =
            environments.findActiveById(rootCase.id)
                ?: WorkEnvironment(
                    metadata = EntityMetadata(id = rootCase.id),
                    namespaceId = rootCase.namespaceId,
                    createdForCaseId = rootCase.id,
                    integrationConfigId = UUID.randomUUID(),
                )
        return worktreePath(environment, rootCase)
    }

    fun fixture(): Fixture {
        val mount = Files.createTempDirectory("agentos-mount-")
        val storage = ExchangeStorageService(ExchangeStorageConfigProperties(mountRoot = mount.toString()), listOf(GitMetadataEntries()))
        val namespaceId = UUID.randomUUID()
        val environments = InMemoryWorkEnvironmentService()

        val authSettings =
            mockk<AuthSettingService> {
                every { findById(any(), any()) } returns
                    BearerTokenAuthSetting(
                        metadata = EntityMetadata(),
                        namespaceId = namespaceId,
                        userId = null,
                        name = "git-service-account",
                        token = "unused-for-file-transport",
                    )
            }
        val serviceAccounts = GitServiceAccountResolver(authSettings)

        val provisioner =
            CaseWorktreeProvisioner(
                runner = runner,
                gitProperties = gitProperties,
                exchangeStorageService = storage,
                environmentService = environments,
                checkoutProvisioner =
                    RepositoryCheckoutProvisioner(
                        runner = runner,
                        gitProperties = gitProperties,
                        exchangeStorageService = storage,
                        checkoutService = InMemoryRepositoryCheckoutService(),
                        serviceAccountResolver = serviceAccounts,
                    ),
                serviceAccountResolver = serviceAccounts,
                setupRunner = WorktreeSetupRunner(gitProperties),
                clock = Clock.systemUTC(),
            )
        fixtureEnvironments[provisioner] = environments
        return Fixture(storage, provisioner, environments, namespaceId)
    }

    fun settings(
        namespaceId: UUID,
        origin: Path,
        setupCommand: String? = null,
    ): GitRepositorySettings =
        GitRepositorySettings(
            configId = UUID.randomUUID(),
            namespaceId = namespaceId,
            repositoryUrl = origin.toUri().toString(),
            mainBranch = "main",
            serviceAuthSettingId = UUID.randomUUID(),
            autoWorktreeForRootCases = true,
            setupCommand = setupCommand,
        )

    fun rootCase(
        namespaceId: UUID,
        title: String,
    ): Case = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = title)

    /** An environment created for [rootCase], as allocation does: it takes the id of the case. */
    fun binding(
        fixture: Fixture,
        rootCase: Case,
        configured: GitRepositorySettings,
    ): WorkEnvironment =
        fixture.environments.create(
            WorkEnvironment(
                metadata = EntityMetadata(id = rootCase.id),
                createdForCaseId = rootCase.id,
                namespaceId = fixture.namespaceId,
                integrationConfigId = configured.configId,
                // Frozen on every environment, as case creation records them.
                settings = configured,
            ),
        )

    /**
     * An environment of the new layout: its worktree is frozen at `<worktreesRoot>/<environment id>`, outside the case
     * Exchange, as allocation records it. [worktreesRoot] need not exist: preparation creates it.
     */
    fun layoutBinding(
        fixture: Fixture,
        rootCase: Case,
        configured: GitRepositorySettings,
        worktreesRoot: Path,
        configPathInRepository: String? = null,
    ): WorkEnvironment =
        fixture.environments.create(
            WorkEnvironment(
                metadata = EntityMetadata(id = rootCase.id),
                createdForCaseId = rootCase.id,
                namespaceId = fixture.namespaceId,
                integrationConfigId = configured.configId,
                settings = configured,
                worktreePath = worktreesRoot.resolve(rootCase.id.toString()).toString(),
                configPathInRepository = configPathInRepository,
            ),
        )

    /** A worktrees root that does not exist yet, in a fresh temporary directory. */
    fun freshWorktreesRoot(): Path = Files.createTempDirectory("agentos-worktrees-").resolve("clone-worktrees")

    /**
     * Cleanup as the worker runs it once the case an environment was created for has been deleted. The environment
     * is [GitWorktreeTestKit.Fixture.environments]'s, the cases that use it are only [root] (deleted).
     */
    fun deletedFamilyLifecycle(f: Fixture, root: Case): GitWorkspaceLifecycleService {
        val removed = root.copy(metadata = root.metadata.copy(removed = true))
        val cases = mockk<io.whozoss.agentos.caseFlow.CaseRepository> {
            every { findByIds(any(), any()) } returns listOf(removed)
            every { findByParent(any()) } returns emptyList()
            every { findUnstampedDescendants(any()) } returns emptyList()
            every { findByEnvironmentId(any(), any()) } answers { if (secondArg()) listOf(removed) else emptyList() }
        }
        return GitWorkspaceLifecycleService(f.environments, cases,
            mockk { every { getObject() } returns mockk { every { hasRunningExecutions(any()) } returns false; every { getAllActiveCases() } returns emptyList() } },
            CaseWorkspaceResolver(cases, f.environments, f.storage), f.storage, runner)
    }

    fun commitIdentity(path: Path) {
        rawGit(path, "config", "user.email", "ci@example.com")
        rawGit(path, "config", "user.name", "CI")
        rawGit(path, "config", "commit.gpgsign", "false")
    }
}
