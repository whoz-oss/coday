package io.whozoss.agentos.git

import io.whozoss.agentos.caseFlow.CaseLaunchGate
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.LaunchDecision
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Holds a run back while its family's workspace is still being prepared.
 *
 * Cloning a repository and installing its dependencies takes minutes. Starting a run before the
 * worktree exists would have the agent's tools resolve to a directory that is not there yet, so
 * the case waits instead. Its message is already persisted, and whatever prepares the workspace must
 * call [io.whozoss.agentos.caseFlow.CaseService.resumeIfPending] once it is ready. Nothing creates a
 * binding yet: worktree allocation, and the sweep that resumes held turns, come with the next change.
 *
 * Failed and removed resources also refuse execution.
 *
 * A released workspace (see [GitWorkspaceReleaseService]) is restored on demand: the first run that reaches
 * the gate sends it back to `REQUESTED` and waits, and the worker resumes the held turn once its preparation
 * settles ([CaseWorkspaceSweep]). Messages are accepted meanwhile, a release is not a removal.
 *
 * Installed only with `agentos.git.workspaces.enabled`: without it, runs start immediately.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitCaseLaunchGate(
    private val workspaces: CaseWorkspaceResolver,
    private val caseRepository: CaseRepository,
    private val lifecycle: GitWorkspaceLifecycleService,
) : CaseLaunchGate {
    override fun launchDecision(caseId: UUID): LaunchDecision {
        // A lookup failure propagates. Answering Wait would park the turn of any case,
        // equipped or not, with nothing left to resume it; the case service reports it instead.
        val workspace = workspaces.resolve(caseId)

        // A terminal case with a binding must not run: the workspace may still exist but the
        // case itself is closed. Refuse rather than Wait so the caller cleans up immediately.
        if (workspace != null && caseRepository.findById(caseId)?.status?.isTerminal() != false) {
            return LaunchDecision.Refuse("Case $caseId is in a terminal status and cannot run")
        }

        return when {
            workspace == null -> LaunchDecision.Admit
            workspace.binding.status == CaseResourceStatus.RELEASED -> {
                // Runs under the family lock (withAdmission): the binding goes back to REQUESTED and the worker recreates it.
                logger.info { "Case $caseId needs the released workspace ${workspace.binding.id}: restoring it" }
                lifecycle.requestRestore(workspace.ownerCaseId)
                LaunchDecision.Wait("Workspace ${workspace.binding.id} is being restored")
            }
            workspace.binding.status == CaseResourceStatus.RELEASING -> {
                LaunchDecision.Wait("Workspace ${workspace.binding.id} is ${workspace.binding.status}")
            }
            workspace.isPending -> {
                val status = workspace.binding.status
                logger.info { "Case $caseId is waiting for workspace ${workspace.binding.id} ($status)" }
                LaunchDecision.Wait("Workspace ${workspace.binding.id} is $status")
            }
            workspace.isUsable -> LaunchDecision.Admit
            else -> {
                // FAILED, DELETING, REMOVED, or any other non-usable, non-pending state.
                // These will never become usable on their own: refuse immediately.
                LaunchDecision.Refuse("Workspace ${workspace.binding.id} is ${workspace.binding.status} and cannot be used")
            }
        }
    }

    override fun withAdmission(caseId: UUID, onAvailable: () -> Unit, action: () -> Unit) {
        val rootId = workspaces.resolve(caseId)?.ownerCaseId
        if (rootId == null) action()
        else WorkspaceLifecycleLocks.tryWithRoot(
            rootId,
            onBusy = { WorkspaceLifecycleLocks.whenAvailable(rootId, caseId, onAvailable) },
            action = action,
        )
    }

    /**
     * A case that no longer exists has no workspace to keep open for: shutdown must not fail on it,
     * nor log a stack trace per case. Any other lookup failure still propagates.
     */
    override fun keepOpenOnShutdown(caseId: UUID): Boolean =
        try {
            workspaces.resolve(caseId) != null
        } catch (e: ResourceNotFoundException) {
            logger.debug { "Case $caseId no longer exists at shutdown: ${e.message}" }
            false
        }

    override fun requireAccepting(caseId: UUID) {
        workspaces.resolve(caseId)?.binding?.let { binding ->
            if (binding.status.isRemovalStarted) {
                throw ConflictException("The workspace is being removed or has been removed")
            }
            if (caseRepository.findById(caseId)?.status?.isTerminal() != false) {
                throw ConflictException("This case is closed and cannot accept new messages")
            }
        }
    }

    /**
     * Rejects reopening only when the workspace binding exists AND its removal has started.
     *
     * Deliberately omits the terminal-status check: that is exactly the condition we are
     * undoing when reopening a killed case. A case whose worktree is gone cannot meaningfully
     * run again, so we block only on the resource lifecycle — not on the case status.
     */
    override fun requireReopenable(caseId: UUID) {
        workspaces.resolve(caseId)?.binding?.let { binding ->
            if (binding.status.isRemovalStarted) {
                throw ConflictException("The workspace is being removed or has been removed")
            }
        }
    }

    companion object : KLogging()
}
