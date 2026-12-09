package io.whozoss.agentos.git

/**
 * Whether a namespace gives each new root case a worktree, as it stands once its settings are read.
 *
 * `autoWorktreeForRootCases` is only the admin's switch and stays as stored, since the settings
 * screen shows it. The switch alone is not enough: a worktree needs a Git root path to be placed
 * from, and that path has no default (it is the admin's statement of where the main clone lives, a
 * guess would put work in the wrong repository). This is the effective notion creation code reads.
 */
enum class WorktreeAutomation {
    /** The switch is off, or the namespace has no Git association. */
    DISABLED,

    /** The switch is on but no `gitRootPath` is set: no new case gets a worktree until one is. */
    MISSING_GIT_ROOT,

    /** A new root case gets a worktree. */
    ENABLED,
}
