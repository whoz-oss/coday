package io.whozoss.agentos.git

import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.git.core.GitCommandResult
import io.whozoss.agentos.git.core.GitCommandRunner
import io.whozoss.agentos.git.core.GitInvocation
import io.whozoss.agentos.git.core.GitRefs
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.nio.file.Path
import java.time.Clock

@Service
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitWorkspaceStatusService(
    private val environments: WorkEnvironmentService,
    private val storage: ExchangeStorageService,
    private val runner: GitCommandRunner,
    private val accounts: GitServiceAccountResolver,
    private val hosting: GitHostingProvider,
    private val clock: Clock,
) {
    /** The settings frozen when the environment was allocated, never the namespace's current ones. */
    fun settings(environment: WorkEnvironment): GitRepositorySettings =
        environment.settings ?: throw ConflictException("No readable settings were recorded for this workspace")

    fun commonGitDir(environment: WorkEnvironment): Path =
        storage.namespaceGitDirectory(environment.namespaceId).toAbsolutePath().normalize()

    /** Git's administrative directory of the environment's worktree, pinned rather than read from its `.git` file. */
    fun worktreeGitDir(environment: WorkEnvironment): Path =
        commonGitDir(environment).worktreeRegistration(environment.id)

    fun view(workspace: CaseWorkspace?): CaseWorkspaceView {
        val environment = workspace?.environment ?: return CaseWorkspaceView(equipped = false)
        return CaseWorkspaceView(
            equipped = true,
            // The UI still reads the case the environment was created for, see WorkEnvironment.createdForCaseId.
            rootCaseId = environment.createdForCaseId,
            status = environment.status,
            branchName = environment.branchName,
            failureReason = environment.failureReason,
            cleanupReason = environment.cleanupReason,
            git = environment.summary,
        )
    }

    fun refresh(environment: WorkEnvironment, path: Path): WorkEnvironment =
        // Network observation must not block message admission or file mutations.
        WorkspaceLifecycleLocks
            .tryWithEnvironment(environment.id, onBusy = { null }) { environments.findActiveById(environment.id) }
            ?.let { current ->
                if (current.status == CaseResourceStatus.READY) publish(current, observe(current, path)) else current
            }
            ?: environment

    /** What one observation found: the branch HEAD is on, and the summary of everything it could read. */
    private data class Observation(
        val branch: String?,
        val summary: GitWorkspaceSummary,
    ) {
        val failed: Boolean get() = summary.error != null
    }

    /**
     * Observe [current], the binding re-read under the lock: the caller's copy may already be stale.
     * Each step reads more, and a failure keeps what the earlier steps read. A detached HEAD has no
     * remote branch and no pull request to look for.
     */
    private fun observe(current: WorkEnvironment, path: Path): Observation =
        listOf<(Observation) -> Observation>(
            { observeBranch(current, it) },
            { observeHead(current, path, it) },
            { progress -> progress.branch?.let { observeRemote(current, it, progress) } ?: progress },
            { progress -> progress.branch?.let { observePullRequest(current, it, progress) } ?: progress },
        ).fold(Observation(current.branchName, GitWorkspaceSummary(observedAt = clock.instant()))) { progress, step ->
            if (progress.failed) progress else attempt(current, progress, step)
        }.also { reportRecovery(current, it) }

    /**
     * The status poll runs on every workspace every few seconds: a failure is reported when it starts (WARN in
     * [attempt]) and its end here, not on each pass. The previous state is the summary persisted by the last poll.
     */
    private fun reportRecovery(current: WorkEnvironment, observation: Observation) {
        if (!observation.failed && current.summary?.error != null) {
            logger.info { "Git status available again for work environment ${current.id}" }
        }
    }

    private fun attempt(
        current: WorkEnvironment,
        progress: Observation,
        step: (Observation) -> Observation,
    ): Observation =
        try {
            step(progress)
        } catch (e: Exception) {
            // Never translate unavailable/stale data into NONE or CLOSED. Fixed public wording: the
            // persisted error is returned by the API. The log keeps the exception message (the runner and
            // GitHubApi never put credentials in it). This runs on every poll of every workspace: WARN only when
            // the status becomes unavailable (the previous poll had no error), DEBUG while it stays so, and the
            // stack trace always at DEBUG. The end of the failure is reported by [reportRecovery].
            if (current.summary?.error == null) {
                logger.warn { "Git status unavailable for work environment ${current.id}: ${e.message}" }
            } else {
                logger.debug { "Git status still unavailable for work environment ${current.id}: ${e.message}" }
            }
            logger.debug(e) { "Git status failure for work environment ${current.id}" }
            progress.copy(summary = progress.summary.copy(prState = PrState.UNKNOWN, error = STATUS_UNAVAILABLE))
        }

    /** The branch HEAD is on. A family without readable settings is not observed. */
    private fun observeBranch(current: WorkEnvironment, progress: Observation): Observation {
        settings(current)
        runner.assertNoHostileLocalConfig(commonGitDir(current))
        val symbolic = runner.run(
            GitInvocation(listOf("symbolic-ref", "--quiet", "HEAD"), gitDir = worktreeGitDir(current)),
        )
        check(symbolic is GitCommandResult.Completed) { "Cannot inspect the worktree branch" }
        val branch = when (symbolic.exitCode) {
            SYMBOLIC_REF_FOUND ->
                symbolic.stdout.trim()
                    .also { check(it.startsWith(GitRefs.HEADS)) { "HEAD resolves outside ${GitRefs.HEADS}" } }
                    .removePrefix(GitRefs.HEADS)
            // A detached HEAD: not an error, and not a branch named HEAD.
            SYMBOLIC_REF_DETACHED -> null
            else -> error("Cannot inspect the worktree branch")
        }
        return progress.copy(branch = branch)
    }

    /** The commit and the local changes of the worktree. */
    private fun observeHead(current: WorkEnvironment, path: Path, progress: Observation): Observation {
        val head = runner.runOrThrow(
            GitInvocation(listOf("rev-parse", "--verify", "HEAD^{commit}"), gitDir = worktreeGitDir(current)),
        )
        val summary = progress.summary.copy(headSha = head, dirty = isDirty(current, path))
        return progress.copy(
            summary = if (progress.branch == null) {
                summary.copy(branchState = BranchState.DETACHED, prState = PrState.NONE)
            } else {
                summary
            },
        )
    }

    /** Whether the remote holds [branch], and how many of the worktree's commits it lacks. */
    private fun observeRemote(current: WorkEnvironment, branch: String, progress: Observation): Observation {
        val settings = settings(current)
        val head = progress.summary.headSha
        val remote = runner.runOrThrow(
            GitInvocation(
                listOf("ls-remote", settings.repositoryUrl, GitRefs.head(branch)),
                gitDir = commonGitDir(current),
                credentials = accounts.resolve(settings, current.creatorUserId),
            ),
        ).lineSequence().firstOrNull { it.isNotBlank() }?.substringBefore('\t')
        val summary = when (remote) {
            null -> progress.summary.copy(branchState = BranchState.LOCAL_ONLY)
            // Nothing to fetch: the remote is exactly at the worktree's commit.
            head -> progress.summary.copy(branchState = BranchState.PUSHED, remoteSha = remote, unpushedCommits = 0)
            else -> compareWithRemote(current, settings, branch, progress.summary)
        }
        return progress.copy(summary = summary)
    }

    /**
     * Fetch [branch] into the family's observed ref and count the worktree's commits it lacks. The count
     * uses the fetched commit rather than the one listed before: the remote may move in between.
     */
    private fun compareWithRemote(
        current: WorkEnvironment,
        settings: GitRepositorySettings,
        branch: String,
        summary: GitWorkspaceSummary,
    ): GitWorkspaceSummary {
        val common = commonGitDir(current)
        val observed = GitRefs.AGENTOS_OBSERVED + current.id
        // Only the objects are needed to count unpushed commits. Never update the agent's
        // refs/remotes/origin/*: `push --force-with-lease` uses them as its expected value.
        runner.runOrThrow(
            GitInvocation(
                listOf("fetch", "--quiet", settings.repositoryUrl, "+${GitRefs.head(branch)}:$observed"),
                gitDir = common,
                credentials = accounts.resolve(settings, current.creatorUserId),
            ),
        )
        val remote = runner.runOrThrow(
            GitInvocation(listOf("rev-parse", "--verify", "$observed^{commit}"), gitDir = common),
        )
        val ahead = runner.runOrThrow(
            GitInvocation(listOf("rev-list", "--count", "$remote..${summary.headSha}"), gitDir = common),
        ).toInt()
        return summary.copy(
            branchState = if (ahead > 0) BranchState.UNPUSHED_COMMITS else BranchState.PUSHED,
            remoteSha = remote,
            unpushedCommits = ahead,
        )
    }

    /** The pull request of [branch], as the forge reports it. */
    private fun observePullRequest(current: WorkEnvironment, branch: String, progress: Observation): Observation {
        // A PR checkout can use a local alias (e.g. pr-1301) instead of its remote branch name.
        // Do not infer a PR from the untouched starting commit shared by every new workspace.
        val head = progress.summary.headSha.takeUnless { it == current.baseSha }
        val pr = hosting.inspect(settings(current), branch, head, current.creatorUserId)
        return progress.copy(
            summary = progress.summary.copy(
                prState = pr.prState,
                prNumber = pr.prNumber,
                prUrl = pr.prUrl,
                prHeadSha = pr.prHeadSha,
            ),
        )
    }

    private fun publish(environment: WorkEnvironment, observation: Observation): WorkEnvironment =
        WorkspaceLifecycleLocks.tryWithEnvironment(environment.id, onBusy = { environment }) {
            val fresh = environments.findActiveById(environment.id)
            // A deletion or a newer observer may have won while the network calls were running.
            when {
                fresh == null -> environment
                fresh.status != CaseResourceStatus.READY -> fresh
                fresh.summary?.observedAt?.isAfter(observation.summary.observedAt) == true -> fresh
                else -> environments.update(fresh.copy(branchName = observation.branch, summary = observation.summary))
            }
        }

    private fun isDirty(environment: WorkEnvironment, path: Path): Boolean {
        // Submodule contents are not inspected: that would run the submodule's own filters.
        // `--no-optional-locks` keeps the observer from refreshing the index the agent is using.
        val result = runner.run(
            GitInvocation(
                listOf(
                    "--no-optional-locks", "status", "--porcelain",
                    "--untracked-files=normal", "--ignore-submodules=dirty",
                ),
                gitDir = worktreeGitDir(environment),
                workTree = path,
            ),
        )
        check(result is GitCommandResult.Completed && result.successful) { "Cannot inspect local Git changes" }
        // Any porcelain entry proves dirty. A bounded, truncated list is sufficient for this boolean.
        return result.stdout.isNotEmpty()
    }

    companion object : KLogging() {
        /** Exit code of `git symbolic-ref --quiet` when HEAD is on a branch. */
        private const val SYMBOLIC_REF_FOUND = 0

        /** Exit code of `git symbolic-ref --quiet` on a detached HEAD. */
        private const val SYMBOLIC_REF_DETACHED = 1

        /** Fixed public wording: the persisted error is returned by the API. */
        const val STATUS_UNAVAILABLE = "Git status unavailable. Check repository access and service account settings."
    }
}
