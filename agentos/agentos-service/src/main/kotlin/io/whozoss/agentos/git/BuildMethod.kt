package io.whozoss.agentos.git

/**
 * How a [WorkEnvironment] is built from the namespace root, frozen when it is allocated.
 *
 * Only [WORKTREE] exists (a detached `git worktree` of the namespace's bare repository). The `method` field is kept on
 * the entity so that its storage does not change when other methods arrive (#2242, step 5): they are added here then,
 * not before.
 */
enum class BuildMethod {
    WORKTREE,
}
