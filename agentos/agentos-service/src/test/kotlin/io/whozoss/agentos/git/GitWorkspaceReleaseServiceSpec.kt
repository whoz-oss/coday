package io.whozoss.agentos.git

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.git.GitWorktreeTestKit.Fixture
import io.whozoss.agentos.git.GitWorktreeTestKit.binding
import io.whozoss.agentos.git.GitWorktreeTestKit.casesOf
import io.whozoss.agentos.git.GitWorktreeTestKit.commitIdentity
import io.whozoss.agentos.git.GitWorktreeTestKit.familyLifecycle
import io.whozoss.agentos.git.GitWorktreeTestKit.fixture
import io.whozoss.agentos.git.GitWorktreeTestKit.originRepository
import io.whozoss.agentos.git.GitWorktreeTestKit.rawGit
import io.whozoss.agentos.git.GitWorktreeTestKit.rootCase
import io.whozoss.agentos.git.GitWorktreeTestKit.runner
import io.whozoss.agentos.git.GitWorktreeTestKit.settings
import io.whozoss.agentos.git.GitWorktreeTestKit.worktreePath
import io.whozoss.agentos.git.core.GitCredentials
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.io.path.exists

/**
 * Which families lose their worktree: inactive ones (or any, under disk pressure) whose work is on the remote.
 *
 * Against a real origin repository, because "safe on the remote" is Git's own answer. The clock is set well after
 * the families were created, so each family is idle unless a test gives it a recent message.
 */
@EnabledIf(PosixOnly::class)
class GitWorkspaceReleaseServiceSpec :
    StringSpec({
        timeout = 180_000

        val later = Clock.fixed(Instant.now().plus(Duration.ofDays(30)), ZoneOffset.UTC)
        val branchPrefix = GitWorkspaceLifecycleService.KEPT_PREFIX

        class Family(
            val f: Fixture,
            val root: Case,
            val child: Case,
            val path: Path,
            val ready: CaseResourceBinding,
            val service: GitWorkspaceReleaseService,
            val lifecycle: GitWorkspaceLifecycleService,
        ) {
            fun binding(): CaseResourceBinding = f.bindings.findByRootCaseId(root.id)!!

            fun pass(): List<UUID> = service.releaseInactiveFamilies { false }
        }

        fun family(
            properties: GitWorkspaceReleaseProperties = GitWorkspaceReleaseProperties(),
            disk: WorktreeDiskGuard? = null,
            messages: (Case, Case) -> Map<UUID, Instant> = { _, _ -> emptyMap() },
        ): Family {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Release policy")
            val child = rootCase(f.namespaceId, "Delegated").copy(parentCaseId = root.id)
            val ready = f.provisioner.ensureReady(binding(f, root, configured), configured, root)
            val cases = casesOf(root, descendants = listOf(child))
            val events = mockk<CaseEventService> {
                every { findLastMessageTimestamps(any()) } answers {
                    messages(root, child).filterKeys { it in firstArg<Collection<UUID>>() }
                }
            }
            val status = GitWorkspaceStatusService(
                bindings = f.bindings,
                storage = f.storage,
                runner = runner,
                accounts = mockk { every { resolve(any(), any()) } returns GitCredentials.UsernamePassword("test", "unused") },
                hosting = mockk(relaxed = true),
                clock = later,
            )
            val lifecycle = familyLifecycle(f, cases, clock = later)
            val service = GitWorkspaceReleaseService(
                bindings = f.bindings,
                cases = cases,
                events = events,
                workspaces = CaseWorkspaceResolver(cases, f.bindings, f.storage),
                status = status,
                lifecycle = lifecycle,
                properties = properties,
                clock = later,
                disk = disk,
            )
            return Family(f, root, child, f.provisioner.worktreePath(root), ready, service, lifecycle)
        }

        fun Family.commit(message: String) {
            commitIdentity(path)
            rawGit(path, "commit", "--quiet", "--allow-empty", "-m", message)
        }

        fun Family.branchPushed(name: String) {
            rawGit(path, "switch", "--quiet", "-c", name)
            commit("Work on $name")
            rawGit(path, "push", "--quiet", "origin", name)
        }

        fun Family.assertKept(reason: String) {
            pass() shouldBe emptyList()
            binding().status shouldBe CaseResourceStatus.READY
            binding().cleanupReason shouldBe branchPrefix + reason
            path.exists() shouldBe true
        }

        "an inactive family whose branch is on the remote is released and reported to the sweep" {
            val family = family()
            family.branchPushed("workflow/pushed")

            family.pass() shouldBe listOf(family.root.id)

            family.binding().status shouldBe CaseResourceStatus.RELEASED
            family.binding().branchName shouldBe "workflow/pushed"
            family.binding().cleanupReason shouldBe null
            family.path.exists() shouldBe false
        }

        "an inactive family detached at its frozen base is released" {
            val family = family()

            family.pass() shouldBe listOf(family.root.id)

            family.binding().status shouldBe CaseResourceStatus.RELEASED
            family.path.exists() shouldBe false
        }

        "a message in a sub-case keeps the whole family, and clears a stale reason" {
            val family = family(messages = { _, child -> mapOf(child.id to later.instant().minus(Duration.ofDays(1))) })
            family.f.bindings.update(family.binding().copy(cleanupReason = "${branchPrefix}Not pushed."))

            family.pass() shouldBe emptyList()

            family.binding().status shouldBe CaseResourceStatus.READY
            family.binding().cleanupReason shouldBe null
            family.path.exists() shouldBe true
        }

        "a message older than the inactivity delay does not keep the family" {
            val family = family(messages = { root, _ -> mapOf(root.id to later.instant().minus(Duration.ofDays(8))) })

            family.pass() shouldBe listOf(family.root.id)
        }

        "a branch with a commit that is not on the remote is kept and named" {
            val family = family()
            family.branchPushed("workflow/ahead")
            family.commit("Only here")

            family.assertKept("The branch 'workflow/ahead' has commits that are not on the remote, or is not on the remote.")
        }

        "a branch the remote does not have is kept" {
            val family = family()
            rawGit(family.path, "switch", "--quiet", "-c", "workflow/local-only")

            family.assertKept("The branch 'workflow/local-only' has commits that are not on the remote, or is not on the remote.")
        }

        "a detached HEAD on a new commit is kept" {
            val family = family()
            family.commit("Detached work")

            family.assertKept("The worktree is on a detached commit that is not on the remote.")
        }

        "a remote that cannot be reached keeps the worktree instead of guessing" {
            val family = family()
            family.branchPushed("workflow/offline")
            val missing = Files.createTempDirectory("agentos-missing-").resolve("gone")
            val settings = family.binding().settings!!
            family.f.bindings.update(family.binding().copy(settings = settings.copy(repositoryUrl = missing.toUri().toString())))

            family.assertKept("Cannot confirm that the work is on the remote.")
        }

        "uncommitted work is kept even when the branch is on the remote" {
            val family = family()
            family.branchPushed("workflow/dirty")
            family.path.resolve("local.txt").toFile().writeText("Unsaved work")

            family.assertKept("The worktree contains uncommitted or untracked work.")
            family.path.resolve("local.txt").toFile().readText() shouldBe "Unsaved work"
        }

        "disk pressure releases a safe family without waiting for its inactivity delay" {
            val disk = WorktreeDiskGuard(GitWorktreeDiskProperties(), SimpleMeterRegistry(), usageOf = { DiskUsage(100, 10) })
            val family = family(disk = disk, messages = { root, _ -> mapOf(root.id to later.instant()) })

            family.pass() shouldBe listOf(family.root.id)

            family.binding().status shouldBe CaseResourceStatus.RELEASED
        }

        "disk pressure never releases work that is not on the remote" {
            val disk = WorktreeDiskGuard(GitWorktreeDiskProperties(), SimpleMeterRegistry(), usageOf = { DiskUsage(100, 10) })
            val family = family(disk = disk, messages = { root, _ -> mapOf(root.id to later.instant()) })
            family.commit("Only here")

            family.assertKept("The worktree is on a detached commit that is not on the remote.")
        }

        "an active family stays when the disk has room" {
            val disk = WorktreeDiskGuard(GitWorktreeDiskProperties(), SimpleMeterRegistry(), usageOf = { DiskUsage(100, 90) })
            val family = family(disk = disk, messages = { root, _ -> mapOf(root.id to later.instant()) })

            family.pass() shouldBe emptyList()

            family.binding().status shouldBe CaseResourceStatus.READY
        }

        "a family restored within the delay is kept, even though its messages are old, and a stale reason is cleared" {
            val family = family(messages = { root, _ -> mapOf(root.id to later.instant().minus(Duration.ofDays(20))) })
            family.f.bindings.update(
                family.binding().copy(
                    restoredAt = later.instant().minus(Duration.ofHours(1)),
                    cleanupReason = "${branchPrefix}Not pushed.",
                ),
            )

            family.pass() shouldBe emptyList()

            family.binding().status shouldBe CaseResourceStatus.READY
            family.binding().cleanupReason shouldBe null
            family.path.exists() shouldBe true
        }

        "a family restored within the delay is kept even under disk pressure" {
            val disk = WorktreeDiskGuard(GitWorktreeDiskProperties(), SimpleMeterRegistry(), usageOf = { DiskUsage(100, 10) })
            val family = family(disk = disk)
            family.f.bindings.update(family.binding().copy(restoredAt = later.instant().minus(Duration.ofHours(1))))

            family.pass() shouldBe emptyList()

            family.binding().status shouldBe CaseResourceStatus.READY
            family.path.exists() shouldBe true
        }

        "a restore older than the delay no longer protects an inactive family" {
            val family = family(messages = { root, _ -> mapOf(root.id to later.instant().minus(Duration.ofDays(20))) })
            family.f.bindings.update(family.binding().copy(restoredAt = later.instant().minus(Duration.ofDays(8))))

            family.pass() shouldBe listOf(family.root.id)

            family.binding().status shouldBe CaseResourceStatus.RELEASED
        }

        "an explicit restore is not undone by the release passes that follow it" {
            val family = family(messages = { root, _ -> mapOf(root.id to later.instant().minus(Duration.ofDays(20))) })
            family.pass() shouldBe listOf(family.root.id)
            family.binding().status shouldBe CaseResourceStatus.RELEASED

            family.lifecycle.restore(family.root.id).restoredAt shouldBe later.instant()
            val settings = family.binding().settings!!
            family.f.provisioner.ensureReady(family.binding(), settings, family.root).status shouldBe CaseResourceStatus.READY

            family.pass() shouldBe emptyList()
            family.pass() shouldBe emptyList()

            family.binding().status shouldBe CaseResourceStatus.READY
            family.path.exists() shouldBe true
        }

        "a release given up because the work is no longer safe hands the held turns back" {
            val family = family()
            family.commit("Only here")
            family.f.bindings.update(family.binding().copy(status = CaseResourceStatus.RELEASING))

            family.pass() shouldBe listOf(family.root.id)

            family.binding().status shouldBe CaseResourceStatus.READY
            family.binding().cleanupReason shouldBe branchPrefix + "The worktree is on a detached commit that is not on the remote."
            family.path.exists() shouldBe true
        }

        "a pause between two families stops the pass before the next one" {
            val family = family()

            family.service.releaseInactiveFamilies { true } shouldBe emptyList()

            family.binding().status shouldBe CaseResourceStatus.READY
            family.path.exists() shouldBe true
        }

        "a disabled release reads and releases nothing" {
            val bindings = mockk<CaseResourceBindingService>()
            val events = mockk<CaseEventService>()
            val lifecycle = mockk<GitWorkspaceLifecycleService>()
            val service = GitWorkspaceReleaseService(
                bindings = bindings,
                cases = mockk(),
                events = events,
                workspaces = mockk(),
                status = mockk(),
                lifecycle = lifecycle,
                properties = GitWorkspaceReleaseProperties(enabled = false),
                clock = later,
            )

            service.releaseInactiveFamilies { false } shouldBe emptyList()

            verify(exactly = 0) { bindings.findByStatusIn(any(), any(), any()) }
            verify(exactly = 0) { lifecycle.release(any(), any()) }
        }
    })
