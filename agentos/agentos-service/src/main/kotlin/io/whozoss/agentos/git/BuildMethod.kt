package io.whozoss.agentos.git

/**
 * How a [WorkEnvironment] is built from the root of its namespace, frozen when it is allocated.
 *
 * Only [WORKTREE] is built today (a detached `git worktree` of the namespace's bare repository). [CLONE] and
 * [COPY] exist so the entity and its storage do not change when they are added (#2242, step 5).
 */
enum class BuildMethod {
    WORKTREE,
    CLONE,
    COPY,
}
