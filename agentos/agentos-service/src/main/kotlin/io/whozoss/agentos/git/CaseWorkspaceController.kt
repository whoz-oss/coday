package io.whozoss.agentos.git

import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The Git workspace of a case, that is its work environment: its state, its changes, and the actions on it.
 *
 * Every route is authorized twice, on purpose. `@PreAuthorize` checks the case the request names; the
 * workspace itself is checked on the case the environment was created for (transitional, see
 * [WorkEnvironment.createdForCaseId]), so for a case with an environment the same action
 * is required there ([CaseWorkspaceAccess]). Holding a sub-case never gives the worktree of its
 * root: delegation does not confer rights. Files are not concerned, each case has its own exchange.
 */
@RestController
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
@RequestMapping(produces = [MediaType.APPLICATION_JSON_VALUE])
class CaseWorkspaceController(
    private val workspaces: CaseWorkspaceResolver,
    private val status: GitWorkspaceStatusService,
    private val lifecycle: GitWorkspaceLifecycleService,
    private val workspaceChanges: GitWorkspaceChangesService,
    private val environments: WorkEnvironmentService,
    private val users: UserService,
    private val permissions: PermissionService,
    private val access: CaseWorkspaceAccess,
) {
    @GetMapping("/api/cases/{caseId}/workspace")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun get(
        @PathVariable caseId: UUID,
    ): CaseWorkspaceView = status.view(authorizedWorkspace(caseId, Action.READ))

    @GetMapping("/api/namespaces/{namespaceId}/workspaces")
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    fun list(
        @PathVariable namespaceId: UUID,
    ): List<CaseWorkspaceView> =
        environments
            .findByParent(namespaceId)
            .filter { canRead(it.createdForCaseId) }
            .mapNotNull { viewUnlessVanished(it) }

    @GetMapping("/api/cases/{caseId}/workspace/changes")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    fun changes(
        @PathVariable caseId: UUID,
    ): ExchangeEnvironment = workspaceChanges.environment(authorizedWorkspace(caseId, Action.READ))

    @GetMapping("/api/cases/{caseId}/workspace/diff")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    fun diff(
        @PathVariable caseId: UUID,
        @RequestParam path: String,
    ): ExchangeFileDiff = workspaceChanges.diff(authorizedWorkspace(caseId, Action.READ), path)

    @PostMapping("/api/cases/{caseId}/workspace/refresh")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun refresh(
        @PathVariable caseId: UUID,
    ): CaseWorkspaceView {
        authorizedWorkspace(caseId, Action.WRITE)?.let { status.refresh(it.environment, it.worktreePath) }
        return get(caseId)
    }

    @PostMapping("/api/cases/{caseId}/workspace/retry")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun retry(
        @PathVariable caseId: UUID,
        @RequestBody(required = false) request: WorkspaceRetryRequest?,
    ): CaseWorkspaceView {
        val workspace = authorizedWorkspace(caseId, Action.WRITE)
        // Transitional (see WorkEnvironment.createdForCaseId): only the case the environment was created for drives its
        // preparation, as only a root case could before environments existed.
        if (workspace != null && workspace.ownerCaseId != caseId) {
            throw ConflictException("Retry the preparation from the case the environment was created for")
        }
        val environmentId = workspace?.environment?.id ?: caseId
        if (request?.acknowledgeSetupReplay == true) lifecycle.acknowledgeSetup(environmentId) else lifecycle.retry(environmentId)
        return get(caseId)
    }

    /** The case's workspace, null for a case on the namespace root, once [action] is established on the case that owns it. */
    private fun authorizedWorkspace(
        caseId: UUID,
        action: Action,
    ): CaseWorkspace? =
        workspaces.resolve(caseId)?.also {
            access.require(users.getCurrentUser().id.toString(), it, action)
        }

    /**
     * The view of an environment already in hand, built without going through the `environmentId` of the case it was
     * created for (which may not carry it any more). A case that vanished from the store is only a problem for the
     * legacy layout, which needs its exchange: it must not hide every other workspace of the namespace.
     */
    private fun viewUnlessVanished(environment: WorkEnvironment): CaseWorkspaceView? =
        try {
            status.view(workspaces.of(environment))
        } catch (e: ResourceNotFoundException) {
            null
        }

    private fun canRead(caseId: UUID): Boolean =
        permissions.hasPermission(
            users.getCurrentUser().id.toString(),
            EntityType.CASE,
            caseId.toString(),
            Action.READ,
        )
}
