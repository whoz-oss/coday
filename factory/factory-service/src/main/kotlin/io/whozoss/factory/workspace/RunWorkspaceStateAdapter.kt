package io.whozoss.factory.workspace

import io.whozoss.factory.casegit.CaseWorkspaceLookup
import io.whozoss.factory.casegit.CaseWorkspaces
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Component

/**
 * The run workspace, from whichever source has it:
 *
 * 1. the Factory-owned `WorkEnvironment` of the run, when one was provisioned
 *    ([WorkEnvironmentWorkspaceStateAdapter], unchanged);
 * 2. otherwise the AgentOS Git workspace of the run's **root case** — the worktree its agent steps
 *    work in — read with `GET /api/apps/case-workspaces/{caseId}`. This is what binds the `build` and
 *    `tests` code steps of a run started with `start_workflow` (no `WorkEnvironment`) to the code the
 *    agents changed, instead of Factory's default repo root.
 *
 * `null` (keep the caller-provided root, the documented no-worktree case) only when nothing says a
 * worktree exists: no namespace given, no root case reserved yet, no AgentOS app key, or a family
 * without a Git workspace. Once AgentOS is asked and cannot answer, the code step fails
 * ([WorkspaceProvisioningCodes.WORKSPACE_STATE_UNAVAILABLE]) instead of running somewhere else.
 *
 * Mapping of the AgentOS status: REQUESTED / PREPARING → PREPARING (the waiter keeps polling);
 * READY → READY with the worktree path; FAILED / DELETING / REMOVED → FAILED.
 */
@Primary
@Component
class RunWorkspaceStateAdapter(
    private val environments: WorkEnvironmentWorkspaceStateAdapter,
    private val workflows: WorkflowRepository,
    private val caseWorkspaces: CaseWorkspaces,
) : WorkspaceStatePort {

    override fun latestForWorkflow(scope: TenantScope, workflowId: String): WorkspaceSnapshot? =
        environments.latestForWorkflow(scope, workflowId)

    override fun latestForWorkflow(scope: TenantScope, namespaceId: String?, workflowId: String): WorkspaceSnapshot? {
        environments.latestForWorkflow(scope, workflowId)?.let { return it }
        if (namespaceId == null) return null
        val rootCaseId = workflows.findInstance(scope, namespaceId, workflowId)?.rootCaseId ?: return null
        return when (val lookup = caseWorkspaces.lookup(rootCaseId)) {
            CaseWorkspaceLookup.NotConfigured -> null
            is CaseWorkspaceLookup.Unavailable -> throw WorkspaceProvisioningException(
                WorkspaceProvisioningCodes.WORKSPACE_STATE_UNAVAILABLE,
                "Could not read the workspace of root case '$rootCaseId' of workflow '$workflowId' from AgentOS: ${lookup.reason}",
                details = mapOf(
                    "workflowId" to workflowId,
                    "caseId" to rootCaseId,
                    "remedy" to "Check FACTORY_AGENTOS_APP_KEY and that AgentOS' `factory` app registration has caseWorkspaces: true.",
                ),
            )
            is CaseWorkspaceLookup.Found -> lookup.toSnapshot(rootCaseId)
        }
    }

    private fun CaseWorkspaceLookup.Found.toSnapshot(rootCaseId: String): WorkspaceSnapshot? {
        if (!equipped) return null
        return when (status) {
            "REQUESTED", "PREPARING" -> WorkspaceSnapshot(status = WorkspaceStatus.PREPARING, caseId = rootCaseId)
            "READY" -> WorkspaceSnapshot(status = WorkspaceStatus.READY, worktreePath = repositoryPath, caseId = rootCaseId)
            else -> WorkspaceSnapshot(
                status = WorkspaceStatus.FAILED,
                caseId = rootCaseId,
                failureReason = failureReason ?: "the AgentOS workspace of the run is ${status ?: "in an unknown state"}",
            )
        }
    }
}
