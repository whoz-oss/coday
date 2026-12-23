package io.whozoss.agentos.git.core

/**
 * Keys of the Git context a case workspace injects into each run's `GIT` integration.
 *
 * The service writes them and the GIT plugin reads them: both depend on this library, so the
 * contract is spelled once.
 */
object GitToolParameters {
    /** Absolute path of the worktree the tools work in. */
    const val WORKING_DIRECTORY: String = "workingDirectory"

    /** Administrative directory of that worktree, pinned by name instead of read from its `.git` file. */
    const val GIT_DIR: String = "gitDir"

    /** Common repository shared by the namespace's worktrees. */
    const val COMMON_GIT_DIR: String = "commonGitDir"

    /** Remote the family was equipped with. */
    const val REPOSITORY_URL: String = "repositoryUrl"

    /** Main branch the family was equipped with. */
    const val MAIN_BRANCH: String = "mainBranch"

    /**
     * Display name of the run initiator, the Git author of the commits made in the workspace.
     * Optional, written by the service only, and read by the plugin only with the rest of the injected
     * context: a saved value is always discarded. Absent when the initiator could not be resolved.
     */
    const val COMMIT_AUTHOR_NAME: String = "commitAuthorName"

    /** Email of the run initiator, the pair of [COMMIT_AUTHOR_NAME]: both are present or both absent. */
    const val COMMIT_AUTHOR_EMAIL: String = "commitAuthorEmail"
}
