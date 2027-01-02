package io.whozoss.agentos.git

import io.whozoss.agentos.caseFlow.CaseWorkspaceRelease
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * [CaseWorkspaceRelease] through [GitWorkspaceLifecycleService.cleanupDeleted]: the one place that removes a worktree,
 * with its refusals (uncommitted work, a lock, a nested worktree, a process still using it) and its retained commit.
 *
 * Installed only with `agentos.git.workspaces.enabled`.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitCaseWorkspaceRelease(
    private val lifecycle: GitWorkspaceLifecycleService,
) : CaseWorkspaceRelease {
    override fun release(rootCaseId: UUID): Boolean =
        try {
            lifecycle.cleanupDeleted(rootCaseId).status == CaseResourceStatus.REMOVED
        } catch (e: Exception) {
            // The lifecycle records its own reason on the binding; the exception can name a path.
            logger.warnSafe(e) { "Could not release the worktree of the case family $rootCaseId" }
            false
        }

    private companion object : KLogging()
}
