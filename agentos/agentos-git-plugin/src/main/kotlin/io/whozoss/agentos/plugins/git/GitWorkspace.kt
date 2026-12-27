package io.whozoss.agentos.plugins.git

import io.whozoss.agentos.git.core.GitCommandResult
import io.whozoss.agentos.git.core.GitCommandRunner
import io.whozoss.agentos.git.core.GitCredentials
import io.whozoss.agentos.git.core.GitInvocation
import io.whozoss.agentos.git.core.GitOutputFormat
import io.whozoss.agentos.git.core.GitPushLease
import io.whozoss.agentos.git.core.GitRefNames
import io.whozoss.agentos.git.core.GitRefs
import io.whozoss.agentos.git.core.GitVersion
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * Git operations in the family's worktree or the configured repository, run through the service's
 * hardened runner.
 *
 * Local commands pin `--git-dir` and `--work-tree` from [GitWorkspaceContext]; commands that can
 * run a filter first check the repository configuration. Credentialed commands use the runner's
 * private network context, so nothing an agent wrote in the shared configuration sees the token.
 * A configured repository is read on first use, so a wrong configuration reaches the agent as the
 * tool's answer.
 */
internal class GitWorkspace(
    resolveContext: () -> GitWorkspaceContext,
    private val runner: GitCommandRunner,
    /** Fetch and push, like the service's clone and fetch: `agentos.git.clone-timeout`. */
    private val networkTimeout: Duration,
) {
    constructor(context: GitWorkspaceContext, runner: GitCommandRunner, networkTimeout: Duration) :
        this({ context }, runner, networkTimeout)

    private val context by lazy(resolveContext)

    val mainBranch: String get() = context.mainBranch

    val repositoryUrl: String get() = context.repositoryUrl

    /** Who the commits of this workspace are authored as: see [CommitAuthor]. */
    val commitAuthor: CommitAuthor get() = context.initiator

    /**
     * The checked-out branch, or null on a detached HEAD. Read as a full ref: `--short` answers
     * `heads/<name>` when a tag has the same name.
     */
    fun branch(): String? {
        val result = runner.run(local("symbolic-ref", "--quiet", "HEAD"))
        return when {
            result is GitCommandResult.Completed && result.successful && !result.truncated -> branchOf(result.stdout.trim())
            result is GitCommandResult.Completed && result.exitCode == 1 -> null
            else -> throw GitToolException("Cannot read the current branch: ${describe(result)}")
        }
    }

    private fun branchOf(ref: String): String =
        ref.takeIf { it.startsWith(GitRefs.HEADS) }?.removePrefix(GitRefs.HEADS)
            ?: throw GitToolException("HEAD points outside the branches: $ref")

    fun head(): String? = commitOf("HEAD")

    /** Where the last fetch or push left the remote branch, or null if it was never seen. */
    fun trackedCommit(branch: String): String? = commitOf(GitRefs.remoteTracking(branch))

    fun status(): List<String> {
        guard()
        val output = successful(
            runner.run(
                // An untracked directory is one entry, as in plain `git status`: a dependency or build
                // directory left out of .gitignore must not overflow the output.
                local("status", "--porcelain=v1", "-z", "--untracked-files=normal", "--ignore-submodules=dirty", "--no-renames"),
            ),
            "read the status",
        )
        return output.split(GitOutputFormat.NUL).filter { it.isNotEmpty() }
    }

    fun createBranch(name: String) {
        requireBranchName(name)
        guard()
        if (commitOf(GitRefs.head(name)) != null) throw GitToolException("Branch '$name' already exists")
        successful(runner.run(local("switch", "--quiet", "--create", name)), "create the branch")
    }

    /**
     * Stage [paths] (every change when empty) and commit them. Returns the new commit. With paths,
     * only they are committed: what someone else staged in a shared worktree stays staged for them.
     *
     * The commit is recorded with [author] and [committer], pinned for this invocation only. While a
     * merge is in progress the commit concludes it: every change is committed, never a selection, and only
     * once every conflict was resolved by editing the files.
     */
    fun commit(
        message: String,
        paths: List<String>,
        author: GitForgeAccess.Identity,
        committer: GitForgeAccess.Identity,
    ): String {
        requireAttributionSupport()
        guard()
        val merging = mergeInProgress()
        if (merging) requireMergeConcludable(paths)
        val only = if (paths.isEmpty()) emptyList() else listOf("--") + paths
        successful(runner.run(local("add", "--all", "--", *paths.ifEmpty { listOf(".") }.toTypedArray())), "stage the changes")
        // A merge commit may have the tree of its first parent: it is a commit all the same.
        if (!merging) requireStagedChanges(only)
        successful(
            runner.run(
                local(*identityOptions(author, committer), "commit", "--quiet", "--no-verify", "--no-gpg-sign", "-m", message, *only.toTypedArray()),
            ),
            "commit",
        )
        return head() ?: throw GitToolException("The commit did not produce a HEAD")
    }

    private fun requireStagedChanges(only: List<String>) {
        val staged = runner.run(local("diff", "--cached", "--quiet", "--ignore-submodules=dirty", *only.toTypedArray()))
        when {
            staged is GitCommandResult.Completed && staged.exitCode == 0 -> throw GitToolException("Nothing to commit")
            staged !is GitCommandResult.Completed || staged.exitCode != 1 ->
                throw GitToolException("Cannot inspect the staged changes: ${describe(staged)}")
        }
    }

    /**
     * Merge the remote-tracking `origin/<branch>`, last fetched, into the current branch. Refused with local
     * changes, and when the repository configures a custom merge driver, which would run a program.
     * Signatures are neither verified nor made: no program named by the repository configuration runs.
     * A merge that cannot complete is left in progress for the agent to resolve and conclude with [commit],
     * or to give up with [abortMerge].
     */
    fun merge(
        branch: String,
        message: String?,
        author: GitForgeAccess.Identity,
        committer: GitForgeAccess.Identity,
    ): MergeOutcome {
        requireBranchName(branch)
        requireAttributionSupport()
        guard()
        runner.assertNoMergeDrivers(context.gitDir)
        requireReadyToMerge(branch)
        val messageOptions = message?.let { listOf("-m", it) }.orEmpty()
        val result =
            runner.run(
                local(
                    *identityOptions(author, committer),
                    "merge", "--quiet", "--no-verify", "--no-verify-signatures", "--no-gpg-sign", "--no-edit",
                    *messageOptions.toTypedArray(), GitRefs.remoteTracking(branch),
                ),
            )
        return mergeOutcome(branch, result)
    }

    private fun requireReadyToMerge(branch: String) {
        when {
            mergeInProgress() -> throw GitToolException("A merge is already in progress: conclude it with the commit tool or abort it")
            status().isNotEmpty() -> throw GitToolException("The worktree has local changes: commit them before you merge")
            trackedCommit(branch) == null -> throw GitToolException("Fetch '$branch' first: origin/$branch was never fetched")
        }
    }

    private fun mergeOutcome(
        branch: String,
        result: GitCommandResult,
    ): MergeOutcome {
        val conflicts = if (result is GitCommandResult.Completed && result.exitCode == 1) unmergedPaths() else emptyList()
        return when {
            result is GitCommandResult.Completed && result.successful && !result.truncated ->
                MergeOutcome.Merged(head() ?: throw GitToolException("The merge did not produce a HEAD"))
            conflicts.isNotEmpty() -> MergeOutcome.Conflicts(conflicts)
            else -> throw GitToolException("Could not merge '$branch': ${describe(result)}")
        }
    }

    /** Give up the merge in progress and restore the branch and the files as they were before it. */
    fun abortMerge() {
        guard()
        if (!mergeInProgress()) throw GitToolException("No merge is in progress")
        successful(runner.run(local("merge", "--abort")), "abort the merge")
    }

    private fun mergeInProgress(): Boolean = commitOf("MERGE_HEAD") != null

    /**
     * Whether a merge in progress may be concluded by committing. Nothing is staged before this answers.
     * Refused: a selection of paths; a conflict the tools cannot resolve by editing a file (a file deleted on
     * one side, a mode conflict, a submodule, a binary file); a file still carrying both conflict markers.
     */
    private fun requireMergeConcludable(paths: List<String>) {
        val entriesByPath = unmergedEntries().groupBy { it.path }
        val (editable, unresolvable) = entriesByPath.entries.partition { (path, entries) -> isEditable(entries, workingFile(path)) }
        val unresolved = editable.map { it.key }.filter { hasConflictMarkers(workingFile(it)) }
        when {
            paths.isNotEmpty() -> throw GitToolException("A merge is in progress: commit every change, without paths, to conclude it")
            unresolvable.isNotEmpty() ->
                throw GitToolException(
                    "These conflicts cannot be resolved with the Git tools: ${unresolvable.joinToString(", ") { it.key }}. " +
                        "Abort the merge with git_merge abort: true",
                )
            unresolved.isNotEmpty() ->
                throw GitToolException("Conflicts remain in: ${unresolved.joinToString(", ")}. Resolve them before you conclude the merge")
        }
    }

    private fun workingFile(path: String): Path = context.workingDirectory.resolve(path)

    /** A conflict an agent resolves by editing the file: both sides kept the file, with the same mode, as text. */
    private fun isEditable(
        entries: List<UnmergedEntry>,
        file: Path,
    ): Boolean {
        val ours = entries.firstOrNull { it.stage == STAGE_OURS }
        val theirs = entries.firstOrNull { it.stage == STAGE_THEIRS }
        return ours != null && theirs != null && ours.mode == theirs.mode && ours.mode != GITLINK_MODE && !isBinary(file)
    }

    /** Git's own heuristic: a NUL byte in the first 8000 bytes. A missing file is not binary. */
    private fun isBinary(file: Path): Boolean =
        runCatching { Files.isRegularFile(file) && Files.newInputStream(file).use { it.readNBytes(BINARY_SNIFF_BYTES) }.contains(0.toByte()) }
            .getOrDefault(false)

    /** Both of Git's conflict markers at the start of a line: one alone is more likely legitimate content. */
    private fun hasConflictMarkers(file: Path): Boolean =
        runCatching {
            Files.isRegularFile(file) &&
                Files.readAllLines(file, Charsets.ISO_8859_1).let { lines ->
                    lines.any { it.startsWith("<<<<<<< ") } && lines.any { it.startsWith(">>>>>>> ") }
                }
        }.getOrDefault(false)

    /** One index entry of a path Git could not merge by itself. */
    private data class UnmergedEntry(val mode: String, val stage: Int, val path: String)

    /** `ls-files -u -z` prints `<mode> <object> <stage>\t<path>\0` for each stage of each unmerged path. */
    private fun unmergedEntries(): List<UnmergedEntry> =
        successful(runner.run(local("ls-files", "--unmerged", "-z")), "list the conflicts")
            .split(GitOutputFormat.NUL).filter { it.isNotEmpty() }
            .map { entry ->
                val (mode, _, stage) = entry.substringBefore('\t').split(' ')
                UnmergedEntry(mode, stage.toInt(), entry.substringAfter('\t'))
            }

    private fun unmergedPaths(): List<String> = unmergedEntries().map { it.path }.distinct()

    /**
     * Attribution relies on `author.*` and `committer.*` configuration, which Git reads from 2.22. An older
     * binary would ignore them and record the agent as the author, so it is refused before anything happens.
     */
    private fun requireAttributionSupport() {
        val version = runner.version()
        if (version == null || version < MIN_ATTRIBUTION_GIT) {
            throw GitToolException(
                "Cannot attribute the commit: Git $MIN_ATTRIBUTION_GIT or later is required (found ${version ?: "an unreadable version"})",
            )
        }
    }

    /**
     * The identities of a commit, as `-c` options before the subcommand. They outrank every repository and
     * worktree setting, `author.*` and `committer.*` included, which an agent may have written in the
     * shared configuration, and nothing is written to any configuration file: concurrent runs sharing the
     * repository cannot affect each other. The environment is cleared by the runner, so `GIT_AUTHOR_*`
     * cannot interfere either.
     */
    private fun identityOptions(
        author: GitForgeAccess.Identity,
        committer: GitForgeAccess.Identity,
    ): Array<String> =
        arrayOf(
            "-c", "author.name=${author.name}",
            "-c", "author.email=${author.email}",
            "-c", "committer.name=${committer.name}",
            "-c", "committer.email=${committer.email}",
            "-c", "user.name=${committer.name}",
            "-c", "user.email=${committer.email}",
            // Never sign: the signing program would be named by the repository configuration.
            "-c", "commit.gpgsign=false",
        )

    fun fetch(branch: String, token: GitCredentials.UsernamePassword): String {
        requireBranchName(branch)
        successful(
            runner.run(
                GitInvocation(
                    listOf("fetch", "--quiet", context.repositoryUrl, "+${GitRefs.head(branch)}:${GitRefs.remoteTracking(branch)}"),
                    gitDir = context.commonGitDir,
                    timeout = networkTimeout,
                    credentials = token,
                ),
            ),
            "fetch '$branch'",
        )
        return trackedCommit(branch) ?: throw GitToolException("The fetch did not record '$branch'")
    }

    /**
     * Push [branch] to the branch of the same name. With [lease], the remote branch may be rewritten
     * only if it is still where the last fetch or push saw it.
     */
    fun push(branch: String, token: GitCredentials.UsernamePassword, lease: Boolean) {
        val leaseOption = if (lease) listOf(GitPushLease.of(branch, trackedCommit(branch).orEmpty())) else emptyList()
        successful(
            runner.run(
                GitInvocation(
                    listOf("push") + leaseOption + listOf("--", context.repositoryUrl, "${GitRefs.head(branch)}:${GitRefs.head(branch)}"),
                    gitDir = context.commonGitDir,
                    timeout = networkTimeout,
                    credentials = token,
                ),
            ),
            "push '$branch'",
        )
    }

    private fun commitOf(ref: String): String? {
        val result = runner.run(local("rev-parse", "--verify", "--quiet", "$ref^{commit}"))
        return when {
            result is GitCommandResult.Completed && result.successful && !result.truncated -> result.stdout.trim()
            result is GitCommandResult.Completed && result.exitCode == 1 -> null
            else -> throw GitToolException("Cannot read $ref: ${describe(result)}")
        }
    }

    private fun requireBranchName(name: String) {
        if (!GitRefNames.isValidBranchName(name)) throw GitToolException("'$name' is not a valid branch name")
    }

    /** Filters and diff drivers from the shared configuration would run during status, add or commit. */
    private fun guard() = runner.assertNoHostileLocalConfig(context.gitDir)

    private fun local(vararg args: String) =
        GitInvocation(
            args.toList(),
            gitDir = context.gitDir,
            workTree = context.workingDirectory,
            workingDirectory = context.workingDirectory,
        )

    private fun successful(result: GitCommandResult, action: String): String {
        if (result is GitCommandResult.Completed && result.successful && !result.truncated) return result.stdout
        throw GitToolException("Could not $action: ${describe(result)}")
    }

    private fun describe(result: GitCommandResult): String =
        when (result) {
            is GitCommandResult.Completed -> result.stderr.trim().ifEmpty { result.stdout.trim() }
                .ifEmpty { "git exited with ${result.exitCode}" }.take(MAX_MESSAGE)
            is GitCommandResult.TimedOut -> "timed out after ${result.timeout}"
            is GitCommandResult.Failed -> result.message.take(MAX_MESSAGE)
        }

    internal companion object {
        /** Longest Git explanation returned to the agent. */
        const val MAX_MESSAGE = 1_000

        /** Oldest Git that reads `author.*` and `committer.*` from configuration. */
        val MIN_ATTRIBUTION_GIT = GitVersion(2, 22)

        private const val STAGE_OURS = 2
        private const val STAGE_THEIRS = 3

        /** The index mode of a submodule. */
        private const val GITLINK_MODE = "160000"

        private const val BINARY_SNIFF_BYTES = 8_000
    }
}

/** How a merge ended: concluded, or left in progress with the paths the agent must resolve. */
internal sealed interface MergeOutcome {
    data class Merged(val head: String) : MergeOutcome

    data class Conflicts(val paths: List<String>) : MergeOutcome
}
