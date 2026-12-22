package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.git.GitWorktreeTestKit.advanceOrigin
import io.whozoss.agentos.git.GitWorktreeTestKit.deletedFamilyLifecycle
import io.whozoss.agentos.git.GitWorktreeTestKit.fixture
import io.whozoss.agentos.git.GitWorktreeTestKit.freshWorktreesRoot
import io.whozoss.agentos.git.GitWorktreeTestKit.layoutBinding
import io.whozoss.agentos.git.GitWorktreeTestKit.originRepository
import io.whozoss.agentos.git.GitWorktreeTestKit.rawGit
import io.whozoss.agentos.git.GitWorktreeTestKit.rootCase
import io.whozoss.agentos.git.GitWorktreeTestKit.settings
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * An environment that froze a worktree path gets its worktree there, outside every Exchange, and the
 * rest of the workspace lifecycle follows the environment rather than the legacy `repo/` rule. Every name is
 * the environment's id, which is the id of the case it was created for.
 *
 * Real repositories, like the specs of the legacy layout, which keep covering `repo/` unchanged.
 */
@EnabledIf(PosixOnly::class)
class CaseWorktreeNewLayoutSpec :
    StringSpec({
        timeout = 180_000

        "the worktree is created at <worktrees root>/<root case id>, detached at the frozen base, outside the case Exchange" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "New layout")
            val worktrees = freshWorktreesRoot()
            val exchange = f.storage.caseRoot(f.namespaceId, root.id, root.metadata.created)
            Files.createDirectories(exchange).resolve("attachment.txt").writeText("A document")

            val ready = f.provisioner.ensureReady(layoutBinding(f, root, configured, worktrees), configured, root)

            val worktree = worktrees.resolve(root.id.toString())
            ready.status shouldBe CaseResourceStatus.READY
            f.provisioner.worktreePath(ready, root) shouldBe worktree.toAbsolutePath().normalize()
            worktree.resolve("README.md").readText() shouldBe "v1\n"
            rawGit(worktree, "branch", "--show-current").trim() shouldBe ""
            rawGit(worktree, "rev-parse", "HEAD").trim() shouldBe ready.baseSha
            // Nothing of the checkout is in the case Exchange, which only holds documents.
            exchange.resolve("repo").exists() shouldBe false
            f.storage.listManifest(exchange, ExchangeScope.CASE).map { it.path } shouldBe listOf("attachment.txt")
        }

        "the worktrees root is created when missing" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Missing root")
            val worktrees = freshWorktreesRoot()
            worktrees.exists() shouldBe false

            f.provisioner.ensureReady(layoutBinding(f, root, configured, worktrees), configured, root).status shouldBe
                CaseResourceStatus.READY

            Files.isDirectory(worktrees) shouldBe true
        }

        "preparation is idempotent" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Idempotent")
            val created = layoutBinding(f, root, configured, freshWorktreesRoot())

            val first = f.provisioner.ensureReady(created, configured, root)
            val second = f.provisioner.ensureReady(f.environments.findActiveById(root.id)!!, configured, root)

            second.baseSha shouldBe first.baseSha
            second.worktreePath shouldBe created.worktreePath
        }

        "a retry after explicit worktree removal keeps the frozen base after the main branch moved" {
            val f = fixture()
            val origin = originRepository()
            val configured = settings(f.namespaceId, origin)
            val root = rootCase(f.namespaceId, "Frozen base")
            val first = f.provisioner.ensureReady(layoutBinding(f, root, configured, freshWorktreesRoot()), configured, root)
            val frozen = requireNotNull(first.baseSha)
            val worktree = f.provisioner.worktreePath(first, root)

            advanceOrigin(origin)
            rawGit(f.storage.namespaceGitDirectory(f.namespaceId), "worktree", "remove", worktree.toString())
            worktree.exists() shouldBe false
            f.environments.markStatus(first.id, CaseResourceStatus.FAILED)

            val retried = f.provisioner.ensureReady(f.environments.findActiveById(root.id)!!, configured, root)

            retried.baseSha shouldBe frozen
            rawGit(worktree, "rev-parse", "HEAD").trim() shouldBe frozen
        }

        "a retry keeps a branch created by an agent and its local work" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Agent workflow")
            val ready = f.provisioner.ensureReady(layoutBinding(f, root, configured, freshWorktreesRoot()), configured, root)
            val path = f.provisioner.worktreePath(ready, root)
            rawGit(path, "switch", "-c", "agent-chosen-name")
            path.resolve("local.txt").writeText("work in progress")

            f.provisioner.ensureReady(ready, configured, root)

            rawGit(path, "branch", "--show-current").trim() shouldBe "agent-chosen-name"
            path.resolve("local.txt").readText() shouldBe "work in progress"
        }

        "the registration is named after the leaf directory, the root case id, so adoption renames nothing" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Pinned registration")
            val ready = f.provisioner.ensureReady(layoutBinding(f, root, configured, freshWorktreesRoot()), configured, root)
            val path = f.provisioner.worktreePath(ready, root)
            val registrations =
                f.storage
                    .namespaceGitDirectory(f.namespaceId)
                    .toAbsolutePath()
                    .resolve("worktrees")

            Files.list(registrations).use { entries -> entries.map { it.fileName.toString() }.toList() } shouldBe listOf(root.id.toString())
            Path
                .of(
                    path
                        .resolve(".git")
                        .readText()
                        .trim()
                        .removePrefix("gitdir: "),
                ).toRealPath() shouldBe
                registrations.resolve(root.id.toString()).toRealPath()
        }

        "a populated target directory still fails loudly instead of being wiped" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Occupied")
            val worktrees = freshWorktreesRoot()
            val target = Files.createDirectories(worktrees.resolve(root.id.toString()))
            target.resolve("stray.txt").writeText("already here\n")

            val error =
                shouldThrow<IllegalStateException> {
                    f.provisioner.ensureReady(layoutBinding(f, root, configured, worktrees), configured, root)
                }

            error.message!! shouldContain "already holds"
            target.resolve("stray.txt").exists() shouldBe true
            f.environments.findActiveById(root.id)!!.status shouldBe CaseResourceStatus.FAILED
        }

        "a checkout interrupted before the workspace was ever ready is set aside in the worktrees root, then recreated" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val worktrees = freshWorktreesRoot()
            val first = rootCase(f.namespaceId, "Prepare namespace repository")
            val ready = f.provisioner.ensureReady(layoutBinding(f, first, configured, worktrees), configured, first)
            val root = rootCase(f.namespaceId, "Interrupted checkout")
            val pending = f.environments.update(layoutBinding(f, root, configured, worktrees).copy(baseSha = ready.baseSha))
            val common = f.storage.namespaceGitDirectory(f.namespaceId)
            val path = worktrees.resolve(root.id.toString())
            // Git's own pre-checkout state has valid HEAD/pointers but no index or tracked files.
            rawGit(common, "worktree", "add", "--no-checkout", "--detach", path.toString(), ready.baseSha!!)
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

            f.provisioner.ensureReady(pending, configured, root).status shouldBe CaseResourceStatus.READY

            path.resolve("README.md").readText() shouldBe "v1\n"
            path.resolve("local.txt").exists() shouldBe false
            // Nothing is deleted: the copy sits next to the worktrees, on the same volume, never in support storage.
            val setAside = Files.list(worktrees.resolve(".interrupted")).use { entries -> entries.toList() }.single()
            setAside.fileName.toString().startsWith("${root.id}-") shouldBe true
            setAside.resolve("local.txt").readText() shouldBe "Preserve partial work"
            f.storage
                .workspaceSupportDirectory(f.namespaceId, root.id)
                .resolve("interrupted-checkout-1")
                .exists() shouldBe false
            // The hidden folder is not a worktree: only root case ids name those.
            Files.list(worktrees).use { entries -> entries.map { it.fileName.toString() }.toList() }.toSet() shouldBe
                setOf(first.id.toString(), root.id.toString(), ".interrupted")
        }

        "two namespaces sharing a Git root get distinct worktrees under the same worktrees root" {
            val worktrees = freshWorktreesRoot()
            val a = fixture()
            val b = fixture()
            a.namespaceId shouldNotBe b.namespaceId
            val settingsA = settings(a.namespaceId, originRepository())
            val settingsB = settings(b.namespaceId, originRepository())
            val rootA = rootCase(a.namespaceId, "Namespace A")
            val rootB = rootCase(b.namespaceId, "Namespace B")

            val readyA = a.provisioner.ensureReady(layoutBinding(a, rootA, settingsA, worktrees), settingsA, rootA)
            val readyB = b.provisioner.ensureReady(layoutBinding(b, rootB, settingsB, worktrees), settingsB, rootB)

            val pathA = a.provisioner.worktreePath(readyA, rootA)
            val pathB = b.provisioner.worktreePath(readyB, rootB)
            pathA.parent shouldBe pathB.parent
            pathA shouldNotBe pathB
            pathA.resolve("README.md").readText() shouldBe "v1\n"
            pathB.resolve("README.md").readText() shouldBe "v1\n"
        }

        "a legacy binding without a frozen path still gets repo/ in the root case Exchange" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Legacy")
            val legacy = GitWorktreeTestKit.binding(f, root, configured)

            val ready = f.provisioner.ensureReady(legacy, configured, root)

            ready.worktreePath shouldBe null
            f.provisioner.worktreePath(ready, root) shouldBe
                f.storage
                    .caseRoot(f.namespaceId, root.id, root.metadata.created)
                    .resolve("repo")
                    .toAbsolutePath()
                    .normalize()
            f.provisioner
                .worktreePath(ready, root)
                .resolve("README.md")
                .readText() shouldBe "v1\n"
        }

        "cleanup removes the new-layout worktree of a deleted root case and its set-aside copies, and nothing else" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val worktrees = freshWorktreesRoot()
            val root = rootCase(f.namespaceId, "Deleted")
            val other = rootCase(f.namespaceId, "Surviving")
            val ready = f.provisioner.ensureReady(layoutBinding(f, root, configured, worktrees), configured, root)
            f.provisioner.ensureReady(layoutBinding(f, other, configured, worktrees), configured, other)
            val path = f.provisioner.worktreePath(ready, root)
            val otherPath = f.provisioner.worktreePath(f.environments.findActiveById(other.id)!!, other)
            val exchange = f.storage.caseRoot(f.namespaceId, root.id, root.metadata.created)
            Files.createDirectories(exchange).resolve("attachment.txt").writeText("Keep this document")
            val interrupted = Files.createDirectories(worktrees.resolve(".interrupted"))
            val ownCopy = Files.createDirectories(interrupted.resolve("${root.id}-111")).also { it.resolve("partial.txt").writeText("x") }
            val otherCopy =
                Files
                    .createDirectories(
                        interrupted.resolve("${other.id}-222"),
                    ).also { it.resolve("partial.txt").writeText("y") }

            deletedFamilyLifecycle(f, root).cleanupDeleted(root.id).status shouldBe CaseResourceStatus.REMOVED

            path.exists() shouldBe false
            f.storage
                .namespaceGitDirectory(f.namespaceId)
                .resolve("worktrees/${root.id}")
                .exists() shouldBe false
            ownCopy.exists() shouldBe false
            // The folder is shared by the families of the worktrees root: another family's copy and worktree stay.
            otherCopy.resolve("partial.txt").readText() shouldBe "y"
            otherPath.resolve("README.md").readText() shouldBe "v1\n"
            exchange.resolve("attachment.txt").readText() shouldBe "Keep this document"
            rawGit(f.storage.namespaceGitDirectory(f.namespaceId), "rev-parse", "refs/agentos/retained/${root.id}").trim() shouldBe
                ready.baseSha
        }

        "cleanup keeps a new-layout worktree holding uncommitted work" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Dirty")
            val ready = f.provisioner.ensureReady(layoutBinding(f, root, configured, freshWorktreesRoot()), configured, root)
            val path = f.provisioner.worktreePath(ready, root)
            path.resolve("local.txt").writeText("Unsaved work")

            val retained = deletedFamilyLifecycle(f, root).cleanupDeleted(root.id)

            retained.status shouldBe CaseResourceStatus.DELETING
            retained.cleanupReason shouldBe "The worktree contains uncommitted or untracked work."
            path.resolve("local.txt").readText() shouldBe "Unsaved work"
        }

        "cleanup reconciles the registration of a missing new-layout worktree, whose leaf is the root case id" {
            val f = fixture()
            val configured = settings(f.namespaceId, originRepository())
            val root = rootCase(f.namespaceId, "Missing checkout")
            val ready = f.provisioner.ensureReady(layoutBinding(f, root, configured, freshWorktreesRoot()), configured, root)
            val path = f.provisioner.worktreePath(ready, root)
            path.toFile().deleteRecursively() shouldBe true

            deletedFamilyLifecycle(f, root).cleanupDeleted(root.id).status shouldBe CaseResourceStatus.REMOVED

            f.storage
                .namespaceGitDirectory(f.namespaceId)
                .resolve("worktrees/${root.id}")
                .exists() shouldBe false
            rawGit(f.storage.namespaceGitDirectory(f.namespaceId), "rev-parse", "refs/agentos/retained/${root.id}").trim() shouldBe
                ready.baseSha
        }
    })
