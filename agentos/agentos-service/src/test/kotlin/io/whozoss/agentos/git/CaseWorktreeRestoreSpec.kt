package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.whozoss.agentos.git.GitWorktreeTestKit.Fixture
import io.whozoss.agentos.git.GitWorktreeTestKit.binding
import io.whozoss.agentos.git.GitWorktreeTestKit.casesOf
import io.whozoss.agentos.git.GitWorktreeTestKit.commitIdentity
import io.whozoss.agentos.git.GitWorktreeTestKit.familyLifecycle
import io.whozoss.agentos.git.GitWorktreeTestKit.fixture
import io.whozoss.agentos.git.GitWorktreeTestKit.originRepository
import io.whozoss.agentos.git.GitWorktreeTestKit.rawGit
import io.whozoss.agentos.git.GitWorktreeTestKit.rootCase
import io.whozoss.agentos.git.GitWorktreeTestKit.settings
import io.whozoss.agentos.git.GitWorktreeTestKit.worktreePath
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.exception.ConflictException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText

/**
 * A released family gets its worktree back at the same frozen path, on its branch when it can, and its setup runs
 * again. Real repositories: where the worktree comes back is Git's own state.
 */
@EnabledIf(PosixOnly::class)
class CaseWorktreeRestoreSpec :
    StringSpec({
        timeout = 180_000

        val branch = "workflow/restore"

        class Released(
            val f: Fixture,
            val root: Case,
            val configured: GitRepositorySettings,
            val path: Path,
            val common: Path,
            val head: String,
            val setupRuns: Path,
            val usage: AtomicReference<DiskUsage>,
        ) {
            /** The explicit restore, then the worker's preparation. */
            fun restore(): CaseResourceBinding {
                familyLifecycle(f, casesOf(root)).restore(root.id).status shouldBe CaseResourceStatus.REQUESTED
                return f.provisioner.ensureReady(f.bindings.findByRootCaseId(root.id)!!, configured, root)
            }
        }

        /** A family on [branch], pushed, then released, with a setup command that logs each run outside the worktree. */
        fun released(onBranch: Boolean = true): Released {
            val setupRuns = Files.createTempDirectory("agentos-setup-runs-").resolve("runs")
            val usage = AtomicReference(DiskUsage(100, 50))
            val disk = WorktreeDiskGuard(GitWorktreeDiskProperties(), SimpleMeterRegistry(), usageOf = { usage.get() })
            val f = fixture(disk)
            val configured = settings(f.namespaceId, originRepository(), "echo run >> '$setupRuns'")
            val root = rootCase(f.namespaceId, "Restore")
            f.provisioner.ensureReady(binding(f, root, configured), configured, root)
            val path = f.provisioner.worktreePath(root)
            if (onBranch) {
                rawGit(path, "switch", "--quiet", "-c", branch)
                commitIdentity(path)
                rawGit(path, "commit", "--quiet", "--allow-empty", "-m", "Pushed work")
                rawGit(path, "push", "--quiet", "origin", branch)
            }
            val head = rawGit(path, "rev-parse", "HEAD").trim()
            val released = familyLifecycle(f, casesOf(root))
                .release(root.id, GitWorkspaceLifecycleService.ReleaseCandidate(head, branch.takeIf { onBranch }))
            released.status shouldBe CaseResourceStatus.RELEASED
            path.exists() shouldBe false
            setupRuns.readLines().size shouldBe 1
            return Released(f, root, configured, path, f.storage.namespaceGitDirectory(f.namespaceId), head, setupRuns, usage)
        }

        fun Released.currentBranch() = rawGit(path, "branch", "--show-current").trim()

        fun Released.currentHead() = rawGit(path, "rev-parse", "HEAD").trim()

        "the worktree comes back at the same path on its local branch, and its setup runs again" {
            val family = released()

            val ready = family.restore()

            ready.status shouldBe CaseResourceStatus.READY
            ready.setup shouldBe SetupState.COMPLETED
            family.currentBranch() shouldBe branch
            family.currentHead() shouldBe family.head
            family.path.resolve("README.md").readText() shouldBe "v1\n"
            family.setupRuns.readLines().size shouldBe 2
        }

        "the worktree comes back from the remote branch when the local one is gone" {
            val family = released()
            rawGit(family.common, "branch", "-D", branch)

            family.restore().status shouldBe CaseResourceStatus.READY

            family.currentBranch() shouldBe branch
            family.currentHead() shouldBe family.head
        }

        "the worktree comes back detached at the retained commit when no ref of the branch is left" {
            val family = released()
            rawGit(family.common, "branch", "-D", branch)
            rawGit(family.common, "update-ref", "-d", "refs/remotes/origin/$branch")

            family.restore().status shouldBe CaseResourceStatus.READY

            family.currentBranch() shouldBe ""
            family.currentHead() shouldBe family.head
        }

        "the worktree comes back detached when its branch is checked out in another worktree" {
            val family = released()
            val elsewhere = Files.createTempDirectory("agentos-elsewhere-").resolve("other")
            rawGit(family.common, "worktree", "add", "--quiet", elsewhere.toString(), branch)

            family.restore().status shouldBe CaseResourceStatus.READY

            family.currentBranch() shouldBe ""
            family.currentHead() shouldBe family.head
            rawGit(elsewhere, "branch", "--show-current").trim() shouldBe branch
        }

        "a family released while detached at its base comes back detached at it" {
            val family = released(onBranch = false)

            family.restore().status shouldBe CaseResourceStatus.READY

            family.currentBranch() shouldBe ""
            family.currentHead() shouldBe family.head
        }

        "a restore on a full disk fails the preparation with an explicit reason, creates nothing, and can be retried" {
            val family = released()
            family.usage.set(DiskUsage(100, 1))

            shouldThrow<IllegalStateException> { family.restore() }

            val failed = family.f.bindings.findByRootCaseId(family.root.id)!!
            failed.status shouldBe CaseResourceStatus.FAILED
            failed.failureReason shouldBe WorktreeDiskGuard.DISK_FULL
            family.path.exists() shouldBe false
            // Once there is room again, the explicit retry goes through.
            family.usage.set(DiskUsage(100, 50))
            familyLifecycle(family.f, casesOf(family.root)).retry(family.root.id).status shouldBe CaseResourceStatus.REQUESTED
            family.f.provisioner.ensureReady(family.f.bindings.findByRootCaseId(family.root.id)!!, family.configured, family.root)
                .status shouldBe CaseResourceStatus.READY
            family.currentBranch() shouldBe branch
        }

        "a restore is refused for a family that is not released" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Not released")
            f.provisioner.ensureReady(binding(f, root, configured), configured, root)

            shouldThrow<ConflictException> { familyLifecycle(f, casesOf(root)).restore(root.id) }
            f.bindings.findByRootCaseId(root.id)!!.status shouldBe CaseResourceStatus.READY
        }
    })
