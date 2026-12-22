package io.whozoss.agentos.git

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.core.GitCommandResult
import io.whozoss.agentos.git.core.GitCommandRunner
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.git.core.GitInvocation
import io.whozoss.agentos.git.core.GitLayout
import io.whozoss.agentos.git.core.GitRefs
import mu.KLogging
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.UUID

/**
 * Preparation recovery and local resource cleanup after AgentOS's ordinary soft deletion.
 *
 * Everything here is keyed by the id of the [WorkEnvironment]: its lock, its Git registration, its refs, its
 * support directory. Cleanup is unchanged by the introduction of environments: an environment is removed once the
 * case it was created for is deleted and no live case uses it any more.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitWorkspaceLifecycleService(
    private val environments: WorkEnvironmentService,
    private val cases: CaseRepository,
    private val caseService: ObjectProvider<CaseService>,
    private val workspaces: CaseWorkspaceResolver,
    private val storage: ExchangeStorageService,
    private val runner: GitCommandRunner,
    private val processes: WorkspaceProcessGuard = WorkspaceProcessGuard(),
    private val gitProperties: GitExecutionProperties = GitExecutionProperties(),
) {
    /**
     * Position of the cleanup sweep. Only the worker's sweep reads and writes it, one pass at a time,
     * so passes on different pool threads always see the last position.
     */
    @Volatile
    private var cleanupCursor: WorkEnvironmentCursor? = null

    fun retry(environmentId: UUID): WorkEnvironment =
        requested(environmentId) {
            val e = requireEnvironment(environmentId)
            if (e.status != CaseResourceStatus.FAILED) throw ConflictException("Only failed preparation can be retried")
            if (e.setup ==
                SetupState.STARTED
            ) {
                throw ConflictException("Setup was interrupted; inspect its effects and acknowledge setup recovery first")
            }
            environments.markStatus(e.id, CaseResourceStatus.REQUESTED)
        }

    fun acknowledgeSetup(environmentId: UUID): WorkEnvironment =
        requested(environmentId) {
            val e = requireEnvironment(environmentId)
            if (e.status != CaseResourceStatus.FAILED) throw ConflictException("Workspace is not failed")
            // Only an interrupted setup needs its replay acknowledged. A completed one is never run again.
            if (e.setup != SetupState.STARTED) {
                throw ConflictException("No interrupted setup to acknowledge: retry the preparation instead")
            }
            environments.update(e.copy(setup = SetupState.NOT_STARTED, status = CaseResourceStatus.REQUESTED, failureReason = null))
        }

    /**
     * The existing removed flag is the durable cleanup request. Running in the workspace worker
     * also retries after a restart or while a killed execution is still releasing its tools.
     * PR status and runtime states such as IDLE/KILLED never request removal.
     */
    fun cleanupDeletedCases(stopRequested: () -> Boolean = { Thread.currentThread().isInterrupted }) {
        val statuses = CaseResourceStatus.entries.filter { it != CaseResourceStatus.REMOVED }
        val page = environments.findByStatusIn(statuses, CLEANUP_BATCH_SIZE, cleanupCursor)
        val batch = if (page.isEmpty() && cleanupCursor != null) environments.findByStatusIn(statuses, CLEANUP_BATCH_SIZE) else page
        // Advance even when cleanup fails, so blocked workspaces cannot starve later environments.
        // At the end, start a new sweep to retry earlier rows and observe newly deleted cases.
        cleanupCursor = batch.takeIf { it.size == CLEANUP_BATCH_SIZE }?.last()?.let(WorkEnvironmentCursor::after)
        batch.forEach { environment ->
            if (stopRequested()) return
            try {
                cleanupDeleted(environment.id)
            } catch (e: Exception) {
                logger.warn(e) { "Could not clean work environment ${environment.id} of deleted case ${environment.createdForCaseId}" }
            }
        }
    }

    /**
     * The cases that may still be stopping their execution: every case that uses [environment], removed ones
     * included, and the case it was created for. Only a case with a runtime in this process can be running.
     */
    private fun stoppingMembers(environment: WorkEnvironment): List<UUID> =
        (listOf(environment.createdForCaseId) + cases.findByEnvironmentId(environment.id, withRemoved = true).map { it.id }).distinct()

    fun cleanupDeleted(environmentId: UUID): WorkEnvironment {
        // Deletion is final, so read the owner once, outside the lock: a live environment's lock is never held.
        val environment = requireEnvironment(environmentId)
        val owner = cases.findByIds(listOf(environment.createdForCaseId), withRemoved = true).firstOrNull()
        if (owner == null || !owner.metadata.removed) return environment
        return locked(environmentId) { cleanupRemoved(environmentId, owner) }
    }

    private fun cleanupRemoved(
        environmentId: UUID,
        owner: Case,
    ): WorkEnvironment {
        var b = requireEnvironment(environmentId)
        if (b.status == CaseResourceStatus.REMOVED) return b
        // Deleting a case never cascaded to its children. Their shared files must remain usable.
        if (cases.findByEnvironmentId(environmentId).isNotEmpty()) return withoutUnstampedReason(b)
        // Safety net, kept for as long as `createdForCaseId` exists (to be removed in step 3 of #2242, where deletion
        // becomes explicit): the former family lookup followed `parentCaseId` and so kept the worktree of a case that
        // a migration missed. A live case below the owner with no environment may be one of those.
        val unstamped = cases.findUnstampedDescendants(owner.id)
        if (unstamped.isNotEmpty()) return retainedForUnstamped(b, unstamped)
        b = withoutUnstampedReason(b)
        b = environments.update(b.copy(status = CaseResourceStatus.DELETING))
        var reason = "Cannot confirm that the deleted case has stopped its execution."
        return try {
            if (caseService.getObject().hasRunningExecutions(stoppingMembers(b))) {
                throw ConflictException("A deleted case is still stopping its execution")
            }
            reason = "Cannot resolve the deleted case's workspace directory."
            val path = workspaces.of(b).worktreePath
            reason = "Cannot confirm that local Git configuration is safe for cleanup."
            if (Files.isDirectory(commonGitDir(b))) runner.assertNoHostileLocalConfig(commonGitDir(b))
            if (Files.exists(path)) {
                reason = "Workspace process inspection did not confirm an idle directory. Check running processes and lsof availability."
                // Background jobs, tmux shells or MCP servers an agent left in the worktree.
                processes.stopProcesses(path)
                processes.assertIdle(path)
                val admin = commonGitDir(b).worktreeRegistration(environmentId)
                if (isInterruptedRemoval(b, admin, environmentId)) {
                    // Only this service writes the marker, after the inspection below passed and the
                    // commit was retained: what is missing now is what the killed removal deleted.
                    reason = "Cannot finish a worktree removal that was interrupted."
                    deleteTreeWithoutFollowingLinks(path)
                    deleteTreeWithoutFollowingLinks(admin)
                } else {
                    removeWorktree(b, admin, path, environmentId)
                }
            } else if (Files.isDirectory(commonGitDir(b))) {
                // Reconcile only this deleted environment's registration. Other checkouts may merely
                // be temporarily unavailable and still own indexes, refs and submodule metadata.
                reason = "Cannot safely remove the missing worktree registration. Inspect its index, locks and submodules."
                removeMissingWorktreeRegistration(runner, commonGitDir(b), environmentId, path)
            }
            val support = storage.workspaceSupportDirectory(b.namespaceId, environmentId)
            if (Files.exists(support)) {
                reason = "Workspace support files are still in use or cannot be deleted."
                processes.stopProcesses(support)
                processes.assertIdle(support)
                // Setup can create symlinks. Delete links themselves, never their external targets.
                deleteTreeWithoutFollowingLinks(support)
            }
            // A new-layout environment sets an interrupted checkout aside next to its worktree, not in workspace
            // support: remove the copies of this environment, and only those (the folder is shared by the others).
            setAsideCheckouts(b).forEach { copy ->
                reason = "A checkout set aside during preparation is still in use or cannot be deleted."
                processes.stopProcesses(copy)
                processes.assertIdle(copy)
                deleteTreeWithoutFollowingLinks(copy)
            }
            environments.update(b.copy(status = CaseResourceStatus.REMOVED, cleanupReason = null))
        } catch (e: Exception) {
            val recorded = (e as? CleanupStepFailed)?.reason ?: reason
            if (b.cleanupReason !=
                recorded
            ) {
                logger.warn(e) { "Worktree of work environment $environmentId (deleted case ${owner.id}) retained: $recorded" }
            }
            environments.update(b.copy(cleanupReason = recorded))
        }
    }

    /** The net no longer holds: the reason it recorded must not outlive it. */
    private fun withoutUnstampedReason(b: WorkEnvironment): WorkEnvironment =
        if (b.cleanupReason == UNSTAMPED_DESCENDANTS) environments.update(b.copy(cleanupReason = null)) else b

    /** Records why the worktree is kept, once per reason: the sweep passes here at every tick. */
    private fun retainedForUnstamped(
        b: WorkEnvironment,
        unstamped: List<Case>,
    ): WorkEnvironment {
        if (b.cleanupReason == UNSTAMPED_DESCENDANTS) return b
        logger.warn {
            "Work environment ${b.id} is kept: ${unstamped.size} live case(s) below case ${b.createdForCaseId} have no " +
                "environmentId (first: ${unstamped.first().id}). The migration did not link them; it retries at each start."
        }
        return environments.update(b.copy(cleanupReason = UNSTAMPED_DESCENDANTS))
    }

    /**
     * The interrupted checkouts [CaseWorktreeProvisioner] set aside for [b] in its worktrees root, named
     * `<environment id>-<millis>`. None for a legacy environment, whose copies live in workspace support storage
     * and go with it.
     */
    private fun setAsideCheckouts(b: WorkEnvironment): List<Path> {
        val directory = b.worktreePath?.let { interruptedCheckoutsDirectory(Path.of(it)) } ?: return emptyList()
        if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return emptyList()
        val prefix = "${b.id}-"
        return Files.list(directory).use { entries -> entries.filter { it.fileName.toString().startsWith(prefix) }.toList() }
    }

    /** Each step fails with the reason recorded for the user, never Git's own output. */
    private fun removeWorktree(
        b: WorkEnvironment,
        admin: Path,
        path: Path,
        environmentId: UUID,
    ) {
        // Removal honours status.showUntrackedFiles. Inspect explicitly so a display preference
        // cannot make cleanup discard ordinary untracked agent work. Submodule contents are not
        // inspected: that would run their own filters, and a non-forced removal refuses them anyway.
        val dirty =
            cleanupStep("Cannot inspect local worktree changes before cleanup.") {
                runner.runOrThrow(
                    GitInvocation(
                        listOf("--no-optional-locks", "status", "--porcelain", "--untracked-files=all", "--ignore-submodules=dirty"),
                        gitDir = admin,
                        workTree = path,
                    ),
                )
            }
        if (dirty.isNotEmpty()) throw CleanupStepFailed("The worktree contains uncommitted or untracked work.")
        // An ignored directory can hold an agent's own linked worktree, invisible to the status above.
        cleanupStep("The worktree contains another Git worktree. Remove it or move it out of the workspace first.") {
            check(nestedWorktrees(b, path).isEmpty()) { "The worktree contains another Git worktree." }
        }
        // A detached HEAD is normal here. Worktree removal drops its reflog as well;
        // retain the commit before removal without creating a user branch or a PR.
        cleanupStep("Cannot preserve the worktree's current commit before cleanup.") {
            val head = runner.runOrThrow(GitInvocation(listOf("rev-parse", "--verify", "HEAD^{commit}"), gitDir = admin))
            runner.runOrThrow(
                GitInvocation(
                    listOf("update-ref", "--no-deref", GitRefs.AGENTOS_RETAINED + environmentId, head),
                    gitDir = commonGitDir(b),
                ),
            )
        }
        // Git's remaining safety checks still retain locked worktrees. Documents stay.
        cleanupStep("Git refused to remove the worktree. Inspect its locks and submodules.") {
            val marker = admin.resolve(REMOVAL_MARKER)
            Files.writeString(marker, "$environmentId\n")
            val removal =
                runner.run(
                    GitInvocation(
                        listOf("worktree", "remove", path.toString()),
                        gitDir = commonGitDir(b),
                        timeout = gitProperties.cloneTimeout,
                    ),
                )
            // A refusal changed nothing: forget the marker. A killed or timed-out removal keeps it.
            if (removal is GitCommandResult.Completed && !removal.successful) Files.deleteIfExists(marker)
            check(removal is GitCommandResult.Completed && removal.successful) { "Git did not remove the worktree" }
        }
    }

    /** Run one cleanup step, turning any failure into [reason]. */
    private inline fun <T> cleanupStep(
        reason: String,
        action: () -> T,
    ): T =
        try {
            action()
        } catch (e: Exception) {
            throw CleanupStepFailed(reason, e)
        }

    /** A cleanup step that failed, with the reason recorded on the environment for the user. */
    private class CleanupStepFailed(
        val reason: String,
        cause: Throwable? = null,
    ) : RuntimeException(reason, cause)

    /**
     * A removal killed midway (for example by a redeploy) leaves a half-deleted worktree that every
     * later inspection reports as uncommitted work. It is recognized only when the service's own
     * marker is present, the commit retained before removal is still the worktree's HEAD, and no
     * lock or submodule could hold work the inspection did not cover.
     */
    private fun isInterruptedRemoval(
        b: WorkEnvironment,
        admin: Path,
        environmentId: UUID,
    ): Boolean {
        if (!Files.isRegularFile(admin.resolve(REMOVAL_MARKER), NOFOLLOW_LINKS)) return false
        if (Files.exists(admin.resolve(GitLayout.LOCKED_FILE), NOFOLLOW_LINKS) ||
            Files.exists(admin.resolve(GitLayout.MODULES_DIR), NOFOLLOW_LINKS)
        ) {
            return false
        }
        val retained =
            runner.run(
                GitInvocation(
                    listOf("rev-parse", "--verify", "--quiet", "${GitRefs.AGENTOS_RETAINED}$environmentId^{commit}"),
                    gitDir = commonGitDir(b),
                ),
            )
        val head = runner.run(GitInvocation(listOf("rev-parse", "--verify", "--quiet", "HEAD^{commit}"), gitDir = admin))
        return retained is GitCommandResult.Completed && retained.successful &&
            head is GitCommandResult.Completed && head.successful &&
            retained.stdout.trim() == head.stdout.trim()
    }

    /** Linked worktrees registered inside [path]: a non-forced removal of [path] would delete them. */
    private fun nestedWorktrees(
        b: WorkEnvironment,
        path: Path,
    ): List<Path> {
        val root = path.toRealPath()
        return runner
            .runOrThrow(GitInvocation(listOf("worktree", "list", "--porcelain"), gitDir = commonGitDir(b)))
            .lineSequence()
            .filter { it.startsWith("worktree ") }
            .map { Path.of(it.removePrefix("worktree ")) }
            .map { runCatching { it.toRealPath() }.getOrElse { _ -> it.toAbsolutePath().normalize() } }
            .filter { it != root && it.startsWith(root) }
            .toList()
    }

    private fun commonGitDir(environment: WorkEnvironment) =
        storage.namespaceGitDirectory(environment.namespaceId).toAbsolutePath().normalize()

    private fun requireEnvironment(id: UUID): WorkEnvironment =
        environments.findActiveById(id)
            ?: throw ConflictException("This case has no work environment")

    private fun <T> requested(
        id: UUID,
        action: () -> T,
    ): T =
        WorkspaceLifecycleLocks.tryWithEnvironment(
            id,
            onBusy = { throw ConflictException("The workspace is busy; retry after its current operation completes") },
            action = action,
        )

    private fun <T> locked(
        id: UUID,
        action: () -> T,
    ): T = WorkspaceLifecycleLocks.withEnvironment(id, action)

    companion object : KLogging() {
        /** Written in the registration right before `worktree remove`, which deletes it on success. */
        internal const val REMOVAL_MARKER = "agentos-removal-started"

        internal const val UNSTAMPED_DESCENDANTS =
            "A live case below the case this environment was created for is not linked to its environment: it is kept until " +
                "every such case is linked or deleted."

        /** Environments inspected per worker tick, so a slow cleanup never holds the sweep for long. */
        private const val CLEANUP_BATCH_SIZE = 5
    }
}
