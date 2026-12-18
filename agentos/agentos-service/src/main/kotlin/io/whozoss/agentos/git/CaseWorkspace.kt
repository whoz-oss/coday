package io.whozoss.agentos.git

import io.whozoss.agentos.exception.ConflictException
import java.nio.file.Path
import java.util.UUID

/**
 * The Git workspace of an equipped case family, as seen from any case of the family.
 *
 * It answers one question only: where is the family's worktree, and may it be used right now. It says
 * nothing about where a case's *files* live: every case has its own exchange directory, equipped
 * family or not, and the exchange never goes through this class (see
 * [io.whozoss.agentos.exchange.DefaultExchangeRootResolver]). Git tools, the config path token, the
 * workspace endpoints and the launch gate go through here, and only they.
 *
 * A family that is not equipped has no workspace: [CaseWorkspaceResolver.resolve] answers null rather
 * than an empty object, so that every caller states what it does for an ordinary case.
 *
 * ## Ownership
 *
 * The workspace belongs to the root case, [ownerCaseId], whichever case of the family asked. Rights
 * over it are the invoking user's rights on that root case ([CaseWorkspaceAccess]); delegation never
 * confers them.
 *
 * @property binding the family's workspace binding, with its preparation state.
 * @property worktreePath absolute directory of the worktree: the path frozen on the binding, or for a
 *   legacy binding `repo/` in the root case's exchange directory ([CaseResourceBinding.worktreeDirectory]).
 */
data class CaseWorkspace(
    val binding: CaseResourceBinding,
    val worktreePath: Path,
) {
    /** The root case that owns the workspace, whichever case of the family resolved it. */
    val ownerCaseId: UUID get() = binding.rootCaseId

    /** Whether the worktree may be read or written right now. */
    val isUsable: Boolean get() = binding.status.isUsable

    /** Whether a caller should wait rather than fail: the workspace is still being prepared. */
    val isPending: Boolean get() = binding.status.isPending

    /**
     * The worktree directory, or a failure explaining why the workspace is unavailable.
     *
     * Callers must not fall back to another directory: running a case's commands in the namespace
     * clone, or in a directory the family does not use, silently splits its work across two places.
     */
    fun requireUsable(): Path {
        unavailableReason()?.let { throw ConflictException(it) }
        return worktreePath
    }

    /** Why the workspace cannot be used, null when it can. In terms the person who hit it can act on. */
    fun unavailableReason(): String? =
        when (binding.status) {
            CaseResourceStatus.REQUESTED, CaseResourceStatus.PREPARING -> {
                "The workspace for this case is still being prepared. It will be ready in a moment."
            }

            CaseResourceStatus.FAILED -> {
                "The workspace for this case could not be prepared" + (binding.failureReason?.let { ": $it" } ?: ".")
            }

            CaseResourceStatus.DELETING, CaseResourceStatus.REMOVED -> {
                "The workspace for this case has been removed."
            }

            CaseResourceStatus.RELEASING, CaseResourceStatus.RELEASED -> {
                "The workspace of this case was released: its worktree was removed to free disk space. It is recreated when a message is sent."
            }

            else -> {
                if (isUsable) null else "The workspace for this case is ${binding.status} and cannot be used."
            }
        }

    companion object {
        /**
         * Legacy layout: subdirectory of the root case's exchange that holds the worktree of a binding
         * created before worktree paths were frozen (no [CaseResourceBinding.worktreePath]). New bindings
         * place the worktree outside every exchange, so this only describes existing families.
         */
        const val LEGACY_REPOSITORY_DIRECTORY = "repo"
    }
}
