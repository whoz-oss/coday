package io.whozoss.agentos.project

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.project.ProjectDeletionPreview
import io.whozoss.agentos.sdk.api.project.ReferencingCase
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Deletes a project with everything that belongs to it: its cases (sub-cases included), its members and guests, and its
 * files. Who may ask is decided by the caller (`Project DELETE`: project admin, namespace admin, super-admin).
 *
 * It is a separate class from [ProjectServiceImpl] because it needs [CaseService], which depends on the agent layer:
 * the project service and [ProjectAccessPolicy] must not close that cycle.
 *
 * What "deleting" means for each part:
 * - **cases**: each root case of the project goes through [CaseService.delete], exactly as when a user deletes it. Its
 *   whole subtree is soft-deleted and live runtimes are stopped, the stored events and the case directories stay, as
 *   they do for any deleted case;
 * - **files**: the whole project directory is deleted from disk, for good ([ExchangeStorageService.deleteProjectDirectory]);
 * - **members and guests**: every ADMIN and MEMBER edge on the project is revoked, so nobody holds a role on it;
 * - **the project**: soft-deleted, which frees its name.
 *
 * A project with a running or pending case is refused (409): stopping runs that other members started is not a side
 * effect of a delete. [preview] lists them.
 *
 * The delete is not transactional (it spans the graph and the disk), so it is ordered to be finished by a second call:
 * every step is idempotent and the project itself goes **last**. While it exists, the project-aware permission queries of
 * its cases keep resolving, and a failure at any step leaves a project that can be deleted again. Once its edges are
 * revoked, only a namespace admin or a super-admin still reaches it, which is who finishes a half-done delete.
 */
@Service
class ProjectDeletionService(
    private val projectService: ProjectService,
    private val caseService: CaseService,
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val exchangeStorageService: ExchangeStorageService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
) {
    /** What deleting [projectId] would remove. Changes nothing. 404 when the project does not exist. */
    fun preview(projectId: UUID): ProjectDeletionPreview {
        val project = requireProject(projectId)
        val cases = caseService.findByProject(project.id)
        val running = cases.filter { isBusy(it) }
        val members = resolveMembers(project.id, EntityType.PROJECT, permissionService, userService, project.namespaceId)
        val files = exchangeStorageService.projectFileSummary(project.namespaceId, project.id)
        return ProjectDeletionPreview(
            caseCount = cases.size,
            runningCaseCount = running.size,
            runningCases = running.take(MAX_LISTED_RUNNING_CASES).map { ReferencingCase(it.id, it.title, it.projectId) },
            memberCount = members.count { !it.guest },
            guestCount = members.count { it.guest },
            fileCount = files.files,
            folderCount = files.directories,
        )
    }

    /**
     * Deletes the project. Refused with 409, before anything is written, while a case of it is running or pending.
     * A second call finishes a delete that failed half-way.
     */
    fun delete(
        projectId: UUID,
        callerId: UUID,
    ) {
        val project = requireProject(projectId)
        val cases = caseService.findByProject(project.id)
        val running = cases.filter { isBusy(it) }
        if (running.isNotEmpty()) {
            throw ConflictException(
                "The project has ${running.size} running or pending case(s): stop them before deleting the project",
            )
        }

        // Roots only: deleting a case deletes its subtree, and a case already removed answers false.
        val ids = cases.map { it.id }.toSet()
        cases.filter { it.parentCaseId == null || it.parentCaseId !in ids }.forEach { caseService.delete(it.id) }

        val filesRemoved = exchangeStorageService.deleteProjectDirectory(project.namespaceId, project.id)

        val projectIdText = project.id.toString()
        val holders = permissionService.listUsersWithPermission(EntityType.PROJECT, projectIdText, null).distinct()
        holders.forEach { userId ->
            PermissionRelation.entries.forEach { relation ->
                permissionService.revokePermission(userId, EntityType.PROJECT, projectIdText, relation)
            }
        }

        projectService.delete(project.id)

        // The rights of every case of the project went with it: no user may keep them for the length of the cache.
        permissionService.invalidateAll()
        caseListUpdateBroadcaster.publishCaseCreated(project.namespaceId)
        logger.info {
            "User $callerId deleted project ${project.id} of namespace ${project.namespaceId}: ${cases.size} case(s), " +
                "${holders.size} member(s), $filesRemoved file entry(ies)"
        }
    }

    private fun requireProject(projectId: UUID): Project =
        projectService.findById(projectId) ?: throw ResourceNotFoundException("Project not found: $projectId")

    /** Running, waiting to run, or with a live execution: a case that stops a delete. */
    private fun isBusy(case: Case): Boolean =
        case.status == CaseStatus.RUNNING || case.status == CaseStatus.PENDING || caseService.hasRunningExecutions(listOf(case.id))

    companion object : KLogging() {
        /** How many running cases the preview names: enough to act on, bounded for a project with many. */
        const val MAX_LISTED_RUNNING_CASES = 20
    }
}
