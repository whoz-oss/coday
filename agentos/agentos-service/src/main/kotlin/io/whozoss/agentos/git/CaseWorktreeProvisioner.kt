package io.whozoss.agentos.git

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.core.GitCommandException
import io.whozoss.agentos.git.core.GitCommandResult
import io.whozoss.agentos.git.core.GitCommandRunner
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.git.core.GitInvocation
import io.whozoss.agentos.git.core.GitLayout
import io.whozoss.agentos.git.core.GitRefs
import mu.KLogging
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries

/**
 * Creates a detached worktree at a frozen base. Branches and PRs belong to agent workflows.
 *
 * Where the worktree goes is decided once, at allocation, and read from the binding afterwards
 * ([worktreePath]): `<worktrees root>/<root case id>` outside every Exchange for a binding that froze a
 * path, `repo/` in the root case's Exchange for a legacy binding. Nothing here recomputes it from the
 * namespace settings, so changing them never moves or re-creates an existing worktree.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class CaseWorktreeProvisioner(
    private val runner: GitCommandRunner,
    private val gitProperties: GitExecutionProperties,
    private val exchangeStorageService: ExchangeStorageService,
    private val bindingService: CaseResourceBindingService,
    private val checkoutProvisioner: RepositoryCheckoutProvisioner,
    private val serviceAccountResolver: GitServiceAccountResolver,
    private val setupRunner: WorktreeSetupRunner,
    private val clock: Clock,
    private val disk: WorktreeDiskGuard? = null,
) {
    /**
     * Bring [binding] to [CaseResourceStatus.READY], creating whatever is still missing.
     *
     * @throws GitCommandException when git refuses a step
     * @throws IllegalStateException when the target directory is occupied by something else
     */
    fun ensureReady(
        binding: CaseResourceBinding,
        settings: GitRepositorySettings,
        rootCase: Case,
    ): CaseResourceBinding {
        // Persist the failing operation, never subprocess output or exception messages.
        var failureReason = "Cannot validate the existing worktree. Inspect its location and Git metadata before retrying."
        return try {
            val worktreePath = worktreePath(binding, rootCase)
            val gitDir = exchangeStorageService.namespaceGitDirectory(settings.namespaceId).toAbsolutePath().normalize()
            if (binding.status == CaseResourceStatus.READY &&
                verifyAndAdoptWorktree(worktreePath, gitDir, binding.rootCaseId)
            ) {
                return binding
            }
            // Refused before anything is created or fetched: a new worktree or a restore on a full disk only makes it worse.
            disk?.refusal(worktreePath.parent)?.let { refusal ->
                failureReason = refusal
                error(refusal)
            }
            // Later writes start from this row: the copy received is older than the PREPARING mark.
            val preparing = bindingService.markStatus(binding.id, CaseResourceStatus.PREPARING)
            failureReason = "Cannot prepare the namespace repository. Check its Git settings and service account."
            val checkout = checkoutProvisioner.ensureReady(settings)
            check(checkout.status == RepositoryCheckoutStatus.READY) {
                "The namespace checkout is ${checkout.status}; a case workspace cannot be derived from it yet"
            }

            failureReason = "Cannot fetch the case base. Check repository access, the main branch and local Git configuration."
            val withBase = freezeBaseSha(preparing, settings, gitDir)
            failureReason = "Cannot create or recover the worktree. Inspect its directory and Git registration before retrying."
            setAsideInterruptedCheckout(withBase, gitDir, worktreePath)
            addWorktree(withBase, gitDir, worktreePath)
            val current = bindingService.findByRootCaseId(binding.rootCaseId) ?: withBase
            if (current.setup != SetupState.COMPLETED) {
                failureReason = "Setup was interrupted; inspect its effects and acknowledge its replay before retrying."
                check(current.setup == SetupState.NOT_STARTED) {
                    "Setup was interrupted; acknowledge its replay before retrying"
                }
                bindingService.update(current.copy(setup = SetupState.STARTED))
                failureReason = "Setup failed or was interrupted. Inspect the setup command and its effects before retrying."
                setupRunner.run(settings, worktreePath,
                    exchangeStorageService.workspaceSupportDirectory(binding.namespaceId, binding.rootCaseId))
                val afterSetup = bindingService.findByRootCaseId(binding.rootCaseId) ?: current
                bindingService.update(afterSetup.copy(setup = SetupState.COMPLETED))
            }

            bindingService.markStatus(withBase.id, CaseResourceStatus.READY)
        } catch (e: Exception) {
            logger.error(e) { "Workspace ${binding.rootCaseId}: $failureReason" }
            bindingService.markStatus(
                binding.id,
                CaseResourceStatus.FAILED,
                failureReason = failureReason,
            )
            throw e
        }
    }

    /**
     * Where the family's worktree lives: the path frozen on [binding] when it has one (outside every
     * Exchange, `<worktrees root>/<root case id>`), otherwise `repo/` in [rootCase]'s Exchange, the
     * layout of bindings created before the path was frozen. The rule itself is
     * [CaseResourceBinding.worktreeDirectory], shared with [CaseWorkspaceResolver].
     *
     * Absolute, because git records the worktree location in its own metadata and resolves it
     * from processes whose working directory is not the JVM's.
     */
    fun worktreePath(
        binding: CaseResourceBinding,
        rootCase: Case,
    ): Path =
        binding
            .worktreeDirectory(exchangeStorageService.caseRoot(rootCase.namespaceId, rootCase.id, rootCase.metadata.created))
            .toAbsolutePath()
            .normalize()

    /**
     * Resolve the main branch once and persist it, so every later step and every retry agree on
     * the commit this case started from.
     */
    private fun freezeBaseSha(
        binding: CaseResourceBinding,
        settings: GitRepositorySettings,
        gitDir: Path,
    ): CaseResourceBinding {
        binding.baseSha?.let { return binding }

        runner.assertNoHostileLocalConfig(gitDir)
        val baseRef = GitRefs.AGENTOS_BASE + binding.rootCaseId
        val existing = runner.run(GitInvocation(listOf("rev-parse", "--verify", "$baseRef^{commit}"), gitDir = gitDir))
        if (existing is GitCommandResult.Completed && existing.successful) {
            return bindingService.update(binding.copy(baseSha = existing.stdout.trim()))
        }
        runner.runOrThrow(
            GitInvocation(
                args = listOf("fetch", "--quiet", settings.repositoryUrl, "${GitRefs.head(settings.mainBranch)}:$baseRef"),
                gitDir = gitDir,
                timeout = gitProperties.cloneTimeout,
                credentials = serviceAccountResolver.resolve(settings, binding.familyUserId),
            ),
        )
        val sha =
            runner.runOrThrow(
                GitInvocation(args = listOf("rev-parse", "--verify", "$baseRef^{commit}"), gitDir = gitDir),
            )

        return bindingService.update(binding.copy(baseSha = sha))
    }

    /**
     * A checkout interrupted before the workspace was ever ready (typically a redeploy during
     * `worktree add`) is refused by [verifyAndAdoptWorktree] on every retry. Nothing but Git wrote
     * into it: agents and setup only start once the checkout has completed. Keep its files for
     * inspection, drop its registration, and let the checkout start over.
     *
     * Where the files are kept depends on the layout. A binding that froze a worktree path sets the
     * checkout aside next to it, in `<worktrees root>/.interrupted/<root case id>-<millis>`: the move
     * stays on the volume of the worktree (a rename, never a copy of a large checkout), and the leading
     * dot keeps the folder from ever being taken for a worktree, which are named by root case id. A legacy
     * binding keeps using workspace support storage, as before.
     */
    private fun setAsideInterruptedCheckout(
        binding: CaseResourceBinding,
        gitDir: Path,
        worktreePath: Path,
    ) {
        if (binding.setup != SetupState.NOT_STARTED) return
        val registration =
            try {
                verifyAndAdoptWorktree(worktreePath, gitDir, binding.rootCaseId)
                return
            } catch (e: IncompleteWorktreeException) {
                e.registration
            }
        val setAside =
            when (binding.worktreePath) {
                null ->
                    Files
                        .createDirectories(exchangeStorageService.workspaceSupportDirectory(binding.namespaceId, binding.rootCaseId))
                        .resolve("interrupted-checkout-${clock.millis()}")
                else ->
                    Files
                        .createDirectories(interruptedCheckoutsDirectory(worktreePath))
                        .resolve("${binding.rootCaseId}-${clock.millis()}")
            }
        Files.move(worktreePath, setAside)
        // Its HEAD is the frozen base, still referenced by refs/agentos/base/<root case id>.
        deleteTreeWithoutFollowingLinks(registration)
        logger.warn { "Interrupted checkout of root case ${binding.rootCaseId} set aside in $setAside" }
    }

    private fun addWorktree(
        binding: CaseResourceBinding,
        gitDir: Path,
        worktreePath: Path,
    ) {
        if (verifyAndAdoptWorktree(worktreePath, gitDir, binding.rootCaseId)) return

        // `git worktree add` refuses a target that exists and is not empty. An empty directory is
        // fine, so only a populated one is a real problem — and it is one we must not resolve by
        // deleting whatever is there. (Nothing creates the directory beforehand any more; an empty one can
        // only be a leftover, for instance of a legacy `repo/`, and holds nothing to lose.) A missing
        // target is the normal case, and its parent, the worktrees root, may not exist yet either.
        if (worktreePath.exists()) {
            check(worktreePath.isDirectory()) { "Cannot create a worktree at $worktreePath: a file is in the way" }
            val entries = worktreePath.listDirectoryEntries()
            check(entries.isEmpty()) {
                "Cannot create a worktree at $worktreePath: the directory already holds ${entries.size} entr(ies). " +
                    "Files must not be written there before the workspace is ready."
            }
        } else {
            Files.createDirectories(worktreePath.parent)
        }

        // Do not prune registrations here: another family's checkout may only be temporarily
        // unavailable. Git can allocate a new worktree without discarding its index or metadata.
        runner.runOrThrow(
            GitInvocation(
                args = addArguments(binding, gitDir, worktreePath),
                gitDir = gitDir,
                timeout = gitProperties.cloneTimeout,
            ),
        )
        // Git chooses an administrative name from the leaf directory: the root case id for a worktree
        // of the new layout, which is already the pinned name, and "repo" (or "repo1"...) for a legacy one.
        // Pin it to the root case id so status/lifecycle never trust the writable pointer file.
        check(verifyAndAdoptWorktree(worktreePath, gitDir, binding.rootCaseId)) { "Git did not register the new worktree" }
        logger.info { "Worktree for root case ${binding.rootCaseId} created at $worktreePath (base ${binding.baseSha})" }
    }

    /**
     * What `worktree add` is asked for. A first preparation starts detached at the frozen base. A family whose
     * worktree was released has a retained commit (only a release writes that ref for a family that is still
     * active) and a recorded branch: it comes back on its local branch, else on `origin/<branch>`, else
     * detached at the retained commit. Never anything that parses as an option.
     */
    private fun addArguments(
        binding: CaseResourceBinding,
        gitDir: Path,
        worktreePath: Path,
    ): List<String> {
        val path = worktreePath.toString()
        val retained = resolveCommit(gitDir, "${GitRefs.AGENTOS_RETAINED}${binding.rootCaseId}")
            ?: return listOf("worktree", "add", "--detach", path, requireNotNull(binding.baseSha))
        val branch = binding.branchName?.takeUnless { it.startsWith("-") }
        val detached = listOf("worktree", "add", "--detach", path, retained)
        return when {
            branch == null -> detached
            resolveCommit(gitDir, GitRefs.head(branch)) != null && !checkedOutElsewhere(gitDir, branch) ->
                listOf("worktree", "add", path, branch)
            resolveCommit(gitDir, GitRefs.head(branch)) == null && resolveCommit(gitDir, GitRefs.remoteTracking(branch)) != null ->
                listOf("worktree", "add", "--no-track", "-b", branch, path, GitRefs.remoteTracking(branch))
            else -> detached
        }.also { logger.info { "Worktree of root case ${binding.rootCaseId}: ${it.drop(2).joinToString(" ").replace(path, "<path>")}" } }
    }

    /** The commit [ref] points to, null when there is no such ref. */
    private fun resolveCommit(gitDir: Path, ref: String): String? =
        runner.run(GitInvocation(listOf("rev-parse", "--verify", "--quiet", "$ref^{commit}"), gitDir = gitDir))
            .let { it as? GitCommandResult.Completed }
            ?.takeIf { it.successful }
            ?.stdout?.trim()
            ?.takeIf { it.isNotEmpty() }

    /** Whether another worktree of the repository has [branch] checked out: Git refuses to check it out twice. */
    private fun checkedOutElsewhere(gitDir: Path, branch: String): Boolean =
        runner.runOrThrow(GitInvocation(listOf("worktree", "list", "--porcelain"), gitDir = gitDir))
            .lineSequence()
            .any { it.trim() == "branch ${GitRefs.head(branch)}" }

    /**
     * Whether [path] is the registered worktree of [rootCaseId]: a linked worktree carries a `.git`
     * pointer file, the managed clone a directory. False when there is no pointer at all.
     *
     * Not a pure check: a crash during `worktree add` can leave the registration under Git's own
     * name, or renamed before the pointer was rewritten. A registration that points back to this
     * exact worktree is adopted, by renaming it to the root case id and rewriting the pointer. That
     * rename is a no-op for the new layout, where Git already names the registration after the leaf
     * directory, the root case id; it only does work for legacy worktrees named `repo`.
     *
     * @throws IncompleteWorktreeException when Git registered the worktree but never completed its checkout
     * @throws IllegalStateException when the directory or its registration belongs to something else
     */
    private fun verifyAndAdoptWorktree(path: Path, commonGitDir: Path, rootCaseId: UUID): Boolean {
        val pointer = path.resolve(GitLayout.DOT_GIT)
        if (!Files.exists(pointer, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return false
        val admin = commonGitDir.toRealPath().worktreeRegistration(rootCaseId)
        val registrations = admin.parent
        check(Files.isRegularFile(pointer, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(admin)) {
            "The worktree is not the registered workspace"
        }
        val contents = Files.readString(pointer).trim()
        check(contents.startsWith(GitLayout.GITDIR_POINTER_PREFIX)) { "The worktree has an invalid Git pointer" }
        val target = path.resolve(contents.removePrefix(GitLayout.GITDIR_POINTER_PREFIX)).normalize()
        check(target.parent.toRealPath() == registrations && !Files.isSymbolicLink(target)) {
            "The worktree points to another repository"
        }
        // A crash can leave Git's allocated name, or move it to the pinned name before updating
        // the pointer. Adopt only a registration that points back to this exact worktree.
        val registration = when {
            Files.exists(target) -> target
            Files.isDirectory(admin) -> admin
            else -> error("The worktree registration is missing")
        }
        check(registration.resolve(Files.readString(registration.resolve(GitLayout.COMMON_DIR_FILE)).trim()).normalize().toRealPath() == commonGitDir.toRealPath()) {
            "The worktree no longer belongs to the namespace repository"
        }
        check(registration.resolve(Files.readString(registration.resolve(GitLayout.GITDIR_FILE)).trim()).normalize().toRealPath() == pointer.toRealPath()) {
            "The worktree registration points to another location"
        }
        // HEAD and both pointers are written before checkout starts. They cannot prove that
        // worktree add finished: a crash may leave an initializing lock and no index at all.
        val lock = registration.resolve(GitLayout.LOCKED_FILE)
        if (Files.exists(lock) && Files.readString(lock).trim() == GitLayout.INITIALIZING_LOCK_REASON) {
            throw IncompleteWorktreeException(
                registration,
                "Worktree checkout was interrupted during initialization; inspect and complete its recovery before retrying",
            )
        }
        if (!Files.isRegularFile(registration.resolve(GitLayout.INDEX_FILE), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw IncompleteWorktreeException(
                registration,
                "Worktree checkout has no index; inspect and complete its recovery before retrying",
            )
        }
        if (registration != admin) Files.move(registration, admin)
        if (target != admin) Files.writeString(pointer, "${GitLayout.GITDIR_POINTER_PREFIX}$admin\n")
        runner.runOrThrow(GitInvocation(listOf("rev-parse", "--verify", "HEAD^{commit}"), gitDir = admin))
        return true
    }

    /** Git registered the worktree but never completed its checkout. */
    private class IncompleteWorktreeException(
        val registration: Path,
        message: String,
    ) : IllegalStateException(message)

    companion object : KLogging()
}
