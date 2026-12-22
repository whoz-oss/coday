package io.whozoss.agentos.caseFlow

import java.util.UUID

/**
 * Hook letting an optional capability react to the creation of a case.
 *
 * Declared here, implemented in `io.whozoss.agentos.git`, for the same reason `SubCaseManager`
 * exists: the Git workspace layer needs to read cases, so having the case layer depend on it
 * directly would close a cycle. The case layer depends on this narrow contract instead, and knows
 * nothing about Git.
 *
 * Installed only with `agentos.git.workspaces.enabled`; without it, case creation is unchanged.
 * Implementations must be cheap for the common path: a namespace with no Git association does no
 * work at all here. They may refuse a creation they cannot honour, such as a case that should be
 * equipped under settings that are no longer valid, rather than create it in a state that no retry
 * can repair.
 *
 * `worktree` is the creator's choice for a top-level case, as [CaseService.create] documents: null
 * leaves it to the namespace's settings.
 */
interface CaseWorkspaceProvisioning {
    /** Coordinate configuration before any case write can lock the namespace in the database. */
    fun <T> aroundCreation(case: Case, worktree: Boolean?, action: () -> T): T = action()

    /**
     * Decides, **before** the case is written and inside [aroundCreation], whether the new top-level [case] works in a
     * work environment of its own, and records it. Returns the id of the environment, which the case service stores
     * as [Case.environmentId] in the same write that creates the case, or null when the case uses the namespace root.
     *
     * The decision is taken here and not after the write so that the case carries its environment from its first
     * persisted version: allocating afterwards would mean a second write, and a case returned to the caller (and
     * given a runtime) that does not know its environment yet.
     *
     * It never provisions anything synchronously: it records the intent, leaving the slow part (clone, branch,
     * worktree, setup) to the provisioner. The record is written in the transaction that creates the case, so it
     * is committed or rolled back with it.
     */
    fun allocateEnvironment(case: Case, worktree: Boolean?): UUID?
}
