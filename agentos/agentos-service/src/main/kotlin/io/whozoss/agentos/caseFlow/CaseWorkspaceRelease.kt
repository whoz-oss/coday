package io.whozoss.agentos.caseFlow

import java.util.UUID

/**
 * Lets [CaseHardDeleter] release the Git worktree of a case family, without the case layer knowing anything about Git.
 *
 * Declared here, implemented in `io.whozoss.agentos.git`, for the same reason as [CaseWorkspaceProvisioning]: the Git
 * workspace layer reads cases, so the case layer depends on this narrow contract instead of on it. Installed only with
 * `agentos.git.workspaces.enabled`; without it, nothing can release a worktree.
 */
interface CaseWorkspaceRelease {
    /**
     * Releases the worktree of the family rooted at [rootCaseId], whose cases are all deleted already, through the same
     * checks as the cleanup of any deleted case: a worktree that holds uncommitted work, is locked or is still used by a
     * process is kept.
     *
     * @return true when the family holds no worktree any more, false when it is still there (nothing was forced)
     */
    fun release(rootCaseId: UUID): Boolean
}
