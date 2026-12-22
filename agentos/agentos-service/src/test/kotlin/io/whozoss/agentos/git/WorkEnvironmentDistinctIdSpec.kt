package io.whozoss.agentos.git

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.git.GitWorktreeTestKit.Fixture
import io.whozoss.agentos.git.GitWorktreeTestKit.deletedFamilyLifecycle
import io.whozoss.agentos.git.GitWorktreeTestKit.fixture
import io.whozoss.agentos.git.GitWorktreeTestKit.freshWorktreesRoot
import io.whozoss.agentos.git.GitWorktreeTestKit.originRepository
import io.whozoss.agentos.git.GitWorktreeTestKit.rawGit
import io.whozoss.agentos.git.GitWorktreeTestKit.rootCase
import io.whozoss.agentos.git.GitWorktreeTestKit.runner
import io.whozoss.agentos.git.GitWorktreeTestKit.settings
import io.whozoss.agentos.git.core.GitCredentials
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Everything on disk derives from the id of the [WorkEnvironment], never from the case it was created for.
 *
 * The environments this version allocates (and the ones the migration makes) have `id == createdForCaseId`, so a
 * spec on them cannot tell the two ids apart: a name built from the wrong one would pass. Here the environment has
 * **its own id**, different from the case it was created for, on a real repository, and every name is checked.
 * That pair cannot come out of an allocation of this version, which is the point: step 3 and the following make
 * environments that no case owns, and the names must already be right.
 */
@EnabledIf(PosixOnly::class)
class WorkEnvironmentDistinctIdSpec :
    StringSpec({
        timeout = 180_000

        /** An environment with an id of its own, created for [owner]; its worktree is frozen at `<worktrees>/<its id>`. */
        fun distinct(
            f: Fixture,
            owner: Case,
            configured: GitRepositorySettings,
            worktrees: Path,
            id: UUID = UUID.randomUUID(),
        ): WorkEnvironment =
            f.environments.create(
                WorkEnvironment(
                    metadata = EntityMetadata(id = id),
                    createdForCaseId = owner.id,
                    namespaceId = f.namespaceId,
                    integrationConfigId = configured.configId,
                    settings = configured,
                    worktreePath = worktrees.resolve(id.toString()).toString(),
                    configPathInRepository = "",
                ),
            )

        fun common(f: Fixture) = f.storage.namespaceGitDirectory(f.namespaceId)

        fun refExists(
            f: Fixture,
            ref: String,
        ): Boolean = rawGit(common(f), "rev-parse", "--verify", "--quiet", ref).isNotBlank()

        fun statusService(
            f: Fixture,
            configured: GitRepositorySettings,
        ) = GitWorkspaceStatusService(
            environments = f.environments,
            storage = f.storage,
            runner = runner,
            accounts = mockk { every { resolve(configured, any()) } returns GitCredentials.UsernamePassword("test", "unused") },
            hosting = mockk { every { inspect(any(), any(), any(), any()) } returns GitWorkspaceSummary(prState = PrState.NONE) },
            clock = Clock.systemUTC(),
        )

        "the worktree, the registration, the base ref and the support directory are named after the environment, not its case" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository(), "printf cache > \"${'$'}HOME/cache\"")
            val owner = rootCase(f.namespaceId, "Owner")
            val worktrees = freshWorktreesRoot()
            val environment = distinct(f, owner, configured, worktrees)

            val ready = f.provisioner.ensureReady(environment, configured, owner)

            ready.status shouldBe CaseResourceStatus.READY
            val path = worktrees.resolve(environment.id.toString())
            path.resolve("README.md").readText() shouldBe "v1\n"
            worktrees.resolve(owner.id.toString()).exists() shouldBe false
            f.provisioner.worktreePath(ready, owner) shouldBe path.toAbsolutePath().normalize()
            common(f).resolve("worktrees").resolve(environment.id.toString()).exists() shouldBe true
            common(f).resolve("worktrees").resolve(owner.id.toString()).exists() shouldBe false
            refExists(f, "refs/agentos/base/${environment.id}") shouldBe true
            refExists(f, "refs/agentos/base/${owner.id}") shouldBe false
            f.storage
                .workspaceSupportDirectory(f.namespaceId, environment.id)
                .resolve("cache")
                .readText() shouldBe "cache"
            f.storage.workspaceSupportDirectory(f.namespaceId, owner.id).exists() shouldBe false
        }

        "ensureReady on an environment already prepared converges on the same names, from a restart too" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val owner = rootCase(f.namespaceId, "Owner")
            val environment = distinct(f, owner, configured, freshWorktreesRoot())
            val first = f.provisioner.ensureReady(environment, configured, owner)
            val path = f.provisioner.worktreePath(first, owner)
            rawGit(path, "switch", "-c", "agent-branch")
            path.resolve("local.txt").writeText("work in progress")

            // Ready again: nothing recreated. Then as the sweep does after a crash, back to REQUESTED.
            f.provisioner.ensureReady(first, configured, owner).status shouldBe CaseResourceStatus.READY
            val requested =
                f.environments.update(
                    f.environments.findActiveById(environment.id)!!.copy(status = CaseResourceStatus.REQUESTED),
                )
            f.provisioner.ensureReady(requested, configured, owner).status shouldBe CaseResourceStatus.READY

            rawGit(path, "branch", "--show-current").trim() shouldBe "agent-branch"
            path.resolve("local.txt").readText() shouldBe "work in progress"
            Files.list(common(f).resolve("worktrees")).use { it.map { entry -> entry.fileName.toString() }.toList() } shouldBe
                listOf(environment.id.toString())
        }

        "a pushed branch is observed into the observed ref of the environment" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val owner = rootCase(f.namespaceId, "Owner")
            val environment = distinct(f, owner, configured, freshWorktreesRoot())
            val ready = f.provisioner.ensureReady(environment, configured, owner)
            val path = f.provisioner.worktreePath(ready, owner)
            rawGit(path, "switch", "-c", "agent-branch")
            rawGit(path, "push", "--quiet", "origin", "agent-branch")
            GitWorktreeTestKit.commitIdentity(path)
            rawGit(path, "commit", "--quiet", "--allow-empty", "-m", "Not pushed yet")

            // The remote is behind the worktree: this is the path that fetches into the observed ref.
            val observed = statusService(f, configured).refresh(ready, path)

            observed.summary!!.branchState shouldBe BranchState.UNPUSHED_COMMITS
            observed.summary!!.unpushedCommits shouldBe 1
            refExists(f, "refs/agentos/observed/${environment.id}") shouldBe true
            refExists(f, "refs/agentos/observed/${owner.id}") shouldBe false
            // Published on the stored row of the environment.
            f.environments
                .findActiveById(environment.id)!!
                .summary!!
                .unpushedCommits shouldBe 1
        }

        "a checkout interrupted before the workspace was ready is set aside under the id of the environment" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val worktrees = freshWorktreesRoot()
            val firstOwner = rootCase(f.namespaceId, "Prepare namespace repository")
            val base = f.provisioner.ensureReady(distinct(f, firstOwner, configured, worktrees), configured, firstOwner)
            val owner = rootCase(f.namespaceId, "Interrupted")
            val environment = distinct(f, owner, configured, worktrees).let { f.environments.update(it.copy(baseSha = base.baseSha)) }
            val path = worktrees.resolve(environment.id.toString())
            rawGit(common(f), "worktree", "add", "--no-checkout", "--detach", path.toString(), base.baseSha!!)
            val admin =
                Path.of(
                    path
                        .resolve(".git")
                        .readText()
                        .trim()
                        .removePrefix("gitdir: "),
                )
            admin.resolve("locked").writeText("initializing\n")
            path.resolve("local.txt").writeText("Preserve partial work")

            f.provisioner.ensureReady(environment, configured, owner).status shouldBe CaseResourceStatus.READY

            val setAside = Files.list(worktrees.resolve(".interrupted")).use { it.toList() }.single()
            setAside.fileName.toString().startsWith("${environment.id}-") shouldBe true
            setAside.fileName.toString().startsWith("${owner.id}-") shouldBe false
            setAside.resolve("local.txt").readText() shouldBe "Preserve partial work"
        }

        "the lock of an environment is its own id: admission waits on it, and not on the case it was created for" {
            val f = fixture()
            val owner = rootCase(f.namespaceId, "Owner")
            val user = rootCase(f.namespaceId, "User")
            val environmentId = UUID.randomUUID()
            val environment =
                WorkEnvironment(
                    metadata = EntityMetadata(id = environmentId),
                    createdForCaseId = owner.id,
                    namespaceId = f.namespaceId,
                    integrationConfigId = UUID.randomUUID(),
                    status = CaseResourceStatus.READY,
                    worktreePath = freshWorktreesRoot().resolve(environmentId.toString()).toString(),
                )
            f.environments.create(environment)
            val carrying = user.copy(environmentId = environmentId)
            val cases = mockk<CaseRepository> { every { findByIds(any(), any()) } returns listOf(carrying) }
            val gate = GitCaseLaunchGate(CaseWorkspaceResolver(cases, f.environments, f.storage), cases)
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val owning =
                    executor.submit {
                        WorkspaceLifecycleLocks.withEnvironment(environmentId) {
                            held.countDown()
                            release.await(5, TimeUnit.SECONDS)
                        }
                    }
                held.await(5, TimeUnit.SECONDS) shouldBe true

                var deferred = false
                gate.withAdmission(carrying.id, onAvailable = { deferred = true }) { error("must wait for the environment lock") }
                // The case the environment was created for is a different key: its lock is free.
                WorkspaceLifecycleLocks.tryWithEnvironment(owner.id, onBusy = { false }) { true } shouldBe true
                release.countDown()
                owning.get(5, TimeUnit.SECONDS)
                // The deferred admission is released once the lock of the environment is, and by that lock only.
                deferred shouldBe true
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }

        "cleanup removes everything the environment owns, under its own id, and what is not its own stays" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository(), "printf cache > \"${'$'}HOME/cache\"")
            val worktrees = freshWorktreesRoot()
            val owner = rootCase(f.namespaceId, "Owner")
            val neighbourOwner = rootCase(f.namespaceId, "Neighbour")
            val environment = f.provisioner.ensureReady(distinct(f, owner, configured, worktrees), configured, owner)
            val neighbour = f.provisioner.ensureReady(distinct(f, neighbourOwner, configured, worktrees), configured, neighbourOwner)
            val path = f.provisioner.worktreePath(environment, owner)
            val interrupted = Files.createDirectories(worktrees.resolve(".interrupted"))
            val ownCopy =
                Files
                    .createDirectories(
                        interrupted.resolve("${environment.id}-111"),
                    ).also { it.resolve("partial.txt").writeText("x") }
            // A copy named after the case the environment was created for is not the environment's: it stays.
            val casesCopy =
                Files
                    .createDirectories(
                        interrupted.resolve("${owner.id}-222"),
                    ).also { it.resolve("partial.txt").writeText("y") }

            val removed = deletedFamilyLifecycle(f, owner).cleanupDeleted(environment.id)

            removed.status shouldBe CaseResourceStatus.REMOVED
            path.exists() shouldBe false
            common(f).resolve("worktrees").resolve(environment.id.toString()).exists() shouldBe false
            f.storage.workspaceSupportDirectory(f.namespaceId, environment.id).exists() shouldBe false
            ownCopy.exists() shouldBe false
            casesCopy.resolve("partial.txt").readText() shouldBe "y"
            rawGit(common(f), "rev-parse", "refs/agentos/retained/${environment.id}").trim() shouldBe environment.baseSha
            refExists(f, "refs/agentos/retained/${owner.id}") shouldBe false
            f.provisioner
                .worktreePath(neighbour, neighbourOwner)
                .resolve("README.md")
                .readText() shouldBe "v1\n"
        }
    })
