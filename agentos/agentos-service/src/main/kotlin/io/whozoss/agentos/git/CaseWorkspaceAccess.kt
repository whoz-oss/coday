package io.whozoss.agentos.git

import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Who may use a case's work environment: the permission is checked on the case the environment was created for
 * ([CaseWorkspace.ownerCaseId], transitional, see #2242), whichever case using it the request came through.
 *
 * Delegation does not confer rights. A user who holds a sub-case but not that case cannot read the
 * worktree, run Git in it or have `{{NAMESPACE_CONFIG_PATH}}` follow it, and a user who holds it
 * keeps those rights from a sub-case of someone else's. File access is unrelated and stays on the
 * case's own exchange, see [io.whozoss.agentos.exchange.ExchangeCapabilityService].
 *
 * Installed only with `agentos.git.workspaces.enabled`, like the workspace it guards.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class CaseWorkspaceAccess(
    private val permissionService: PermissionService,
) {
    /** Whether [userId] holds [action] on the case owning [workspace]. A run with no user is denied. */
    fun can(
        userId: String?,
        workspace: CaseWorkspace,
        action: Action,
    ): Boolean = userId != null && can(userId, workspace.ownerCaseId, action)

    fun can(
        userId: String,
        ownerCaseId: UUID,
        action: Action,
    ): Boolean = permissionService.hasPermission(userId, EntityType.CASE, ownerCaseId.toString(), action)

    fun require(
        userId: String?,
        workspace: CaseWorkspace,
        action: Action,
    ) {
        if (!can(userId, workspace, action)) throw AccessDeniedException("Case workspace access denied")
    }
}
