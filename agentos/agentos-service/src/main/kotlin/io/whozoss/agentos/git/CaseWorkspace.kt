package io.whozoss.agentos.git

import io.whozoss.agentos.exception.ConflictException
import java.nio.file.Path
import java.util.UUID

/**
 * The work environment of a case, as seen from any case that uses it.
 *
 * It answers one question only: where is the environment's worktree, and may it be used right now. It says
 * nothing about where a case's *files* live: every case has its own exchange directory, equipped
 * or not, and the exchange never goes through this class (see
 * [io.whozoss.agentos.exchange.DefaultExchangeRootResolver]). Git tools, the config path token, the
 * workspace endpoints and the launch gate go through here, and only they.
 *
 * A case that uses the namespace root has no workspace: [CaseWorkspaceResolver.resolve] answers null rather
 * than an empty object, so that every caller states what it does for an ordinary case.
 *
 * ## Ownership
 *
 * Transitional, see #2242: rights over the environment are the invoking user's rights on the case it was
 * created for, [ownerCaseId], whichever case using it asked ([CaseWorkspaceAccess]). Delegation never confers
 * them.
 *
 * @property environment the work environment, with its preparation state.
 * @property worktreePath absolute directory of the worktree: the path frozen on the environment, or for a
 *   legacy environment `repo/` in the exchange directory of [ownerCaseId] ([WorkEnvironment.worktreeDirectory]).
 */
data class CaseWorkspace(
    val environment: WorkEnvironment,
    val worktreePath: Path,
) {
    /** The case the environment was created for, on which the rights over it are checked. Transitional, see above. */
    val ownerCaseId: UUID get() = environment.createdForCaseId

    /** Whether the worktree may be read or written right now. */
    val isUsable: Boolean get() = environment.status.isUsable

    /** Whether a caller should wait rather than fail: the workspace is still being prepared. */
    val isPending: Boolean get() = environment.status.isPending

    /**
     * The worktree directory, or a failure explaining why the workspace is unavailable.
     *
     * Callers must not fall back to another directory: running a case's commands in the namespace
     * clone, or in a directory the environment does not use, silently splits its work across two places.
     */
    fun requireUsable(): Path {
        unavailableReason()?.let { throw ConflictException(it) }
        return worktreePath
    }

    /** Why the workspace cannot be used, null when it can. In terms the person who hit it can act on. */
    fun unavailableReason(): String? =
        when (environment.status) {
            CaseResourceStatus.REQUESTED, CaseResourceStatus.PREPARING -> {
                "The workspace for this case is still being prepared. It will be ready in a moment."
            }

            CaseResourceStatus.FAILED -> {
                "The workspace for this case could not be prepared" + (environment.failureReason?.let { ": $it" } ?: ".")
            }

            CaseResourceStatus.DELETING, CaseResourceStatus.REMOVED -> {
                "The workspace for this case has been removed."
            }

            else -> {
                if (isUsable) null else "The workspace for this case is ${environment.status} and cannot be used."
            }
        }

    companion object {
        /**
         * Legacy layout: subdirectory of the exchange of [WorkEnvironment.createdForCaseId] that holds the worktree of
         * an environment created before worktree paths were frozen (no [WorkEnvironment.worktreePath]). New
         * environments place the worktree outside every exchange, so this only describes existing ones.
         */
        const val LEGACY_REPOSITORY_DIRECTORY = "repo"
    }
}
