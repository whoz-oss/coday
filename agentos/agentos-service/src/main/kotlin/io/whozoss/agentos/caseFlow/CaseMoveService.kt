package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.api.project.CaseMovePreview
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Moves a root case, with its sub-cases, between the namespace level and the projects of its namespace.
 *
 * What moves: the case and every descendant get the same [Case.projectId]. Nothing moves on disk (the case
 * directory depends on the namespace, the case id and its creation date only), the history keeps its case id, and the
 * namespace resources (agents, integrations, files) stay available since the namespace does not change.
 *
 * The rules, checked before anything is written, in this order:
 * 1. the case exists (404) and the caller administers its namespace: Namespace WRITE, a super-admin included (403);
 * 2. it is a root case (400, "move its root case");
 * 3. the destination is another place of the same namespace: an existing project of the namespace that is not where the
 *    case already is (404 unknown project, 400 other namespace or same place), or the namespace level when the case is
 *    in a project (400 when it already is at namespace level);
 * 4. for a move only: nothing of the tree is running or pending (409).
 *
 * The rights of a case depend on its project, so moving it changes who may read it. The permission cache is cleared
 * once the move is done, otherwise a former project member would keep reading it for the duration of the cache.
 *
 * Like [io.whozoss.agentos.casePlugin.CaseSharingService], this service injects [CaseRepository], not [CaseService]:
 * the run state it needs is asked of [CaseService] through [runningCheck], which the service wires lazily.
 */
@Service
class CaseMoveService(
    private val caseRepository: CaseRepository,
    private val projectService: ProjectService,
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    private val runningCheck: CaseRunningCheck,
) {
    /** A case in the middle of the move: what it is, where it goes, and the tree that goes with it. */
    private class Plan(
        val root: Case,
        val tree: List<Case>,
        val targetProjectId: UUID?,
    )

    /** What moving [caseId] to [targetProjectId] (null: the namespace level) would do. Changes nothing. */
    fun preview(
        callerId: UUID,
        caseId: UUID,
        targetProjectId: UUID?,
    ): CaseMovePreview {
        val plan = plan(callerId, caseId, targetProjectId)
        val leaving = plan.root.projectId?.let { projectService.findById(it) }
        val warnings =
            listOfNotNull(
                leaving?.let {
                    "This case leaves the project \"${it.name}\". The files and the memory of that project it refers to stay " +
                        "there and may no longer be accessible from the destination."
                },
            )
        val members = resolveMembers(plan.root.id, EntityType.CASE, permissionService, userService, plan.root.namespaceId)
        return CaseMovePreview(
            sourceProjectId = plan.root.projectId,
            targetProjectId = plan.targetProjectId,
            warnings = warnings,
            losingAccess = members.filter { losesAccess(it, plan) },
            keptAsCaseGuests = members.filter { keptAsGuest(it, plan) },
        )
    }

    /** Moves the case and its tree. Returns the moved root. */
    fun move(
        callerId: UUID,
        caseId: UUID,
        targetProjectId: UUID?,
    ): Case {
        val plan = plan(callerId, caseId, targetProjectId)
        if (plan.tree.any { isBusy(it) }) {
            throw ConflictException("A case that is running or waiting to run cannot be moved: stop it first")
        }
        // The root first in the plan, so reversed it goes last: descendants first, a failure half-way never leaves a
        // sub-case in a project its root has not reached.
        val moved = plan.tree.reversed().map { caseRepository.saveChange(it) { current -> current.copy(projectId = plan.targetProjectId) } }
        permissionService.invalidateAll()
        caseListUpdateBroadcaster.publishCaseCreated(plan.root.namespaceId)
        logger.info {
            "User $callerId moved case ${plan.root.id} (${plan.tree.size} case(s)) from project ${plan.root.projectId} " +
                "to project ${plan.targetProjectId}"
        }
        return moved.last()
    }

    /** Rules 1 to 3, and the tree. */
    private fun plan(
        callerId: UUID,
        caseId: UUID,
        targetProjectId: UUID?,
    ): Plan {
        val case = caseRepository.findByIds(listOf(caseId)).firstOrNull() ?: throw ResourceNotFoundException("Case not found: $caseId")
        if (!permissionService.hasPermission(callerId.toString(), EntityType.NAMESPACE, case.namespaceId.toString(), Action.WRITE)) {
            throw AccessDeniedException("Only an administrator of the namespace can move a case")
        }
        if (case.parentCaseId != null) throw BadRequestException("A sub-case cannot be moved alone: move its root case")
        requireOtherPlace(case, targetProjectId)
        return Plan(case, listOf(case) + caseRepository.findDescendants(case.id), targetProjectId)
    }

    private fun requireOtherPlace(
        case: Case,
        targetProjectId: UUID?,
    ) {
        when {
            targetProjectId == null && case.projectId == null ->
                throw BadRequestException("The case is already at the namespace level")
            targetProjectId == case.projectId ->
                throw BadRequestException("The case is already in this project")
            targetProjectId != null -> {
                val project =
                    projectService.findById(targetProjectId) ?: throw ResourceNotFoundException("Project not found: $targetProjectId")
                if (project.namespaceId != case.namespaceId) {
                    throw BadRequestException("The project does not belong to the namespace of the case")
                }
            }
        }
    }

    /** Running, waiting to run, or with a live execution: not a case to move. */
    private fun isBusy(case: Case): Boolean =
        case.status == CaseStatus.RUNNING || case.status == CaseStatus.PENDING || runningCheck.hasRunningExecutions(listOf(case.id))

    /**
     * A direct member who loses the case: the destination is a project they hold no relation on, and who is not an admin
     * of the namespace (who reads every case anyway).
     */
    private fun losesAccess(
        member: MemberItem,
        plan: Plan,
    ): Boolean {
        val target = plan.targetProjectId
        return target != null &&
            !permissionService.hasPermission(member.id.toString(), EntityType.NAMESPACE, plan.root.namespaceId.toString(), Action.WRITE) &&
            permissionService.listRelationsForUsers(EntityType.PROJECT, target.toString(), listOf(member.id.toString())).isEmpty()
    }

    /** A direct member with no role on the namespace who stays on a namespace-level case: a case guest. */
    private fun keptAsGuest(
        member: MemberItem,
        plan: Plan,
    ): Boolean = plan.targetProjectId == null && member.guest

    companion object : KLogging()
}

/**
 * Whether a case of the tree is running. A separate interface because [CaseService] depends on the agent layer: a service
 * that only needs this answer must not close that cycle.
 */
interface CaseRunningCheck {
    fun hasRunningExecutions(caseIds: Collection<UUID>): Boolean
}

/** The [CaseRunningCheck] backed by the live runtimes of [CaseService], reached lazily. */
@Service
class CaseServiceRunningCheck(
    @org.springframework.context.annotation.Lazy private val caseService: CaseService,
) : CaseRunningCheck {
    override fun hasRunningExecutions(caseIds: Collection<UUID>): Boolean = caseService.hasRunningExecutions(caseIds)
}
