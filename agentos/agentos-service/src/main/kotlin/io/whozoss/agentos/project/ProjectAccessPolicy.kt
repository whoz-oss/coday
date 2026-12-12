package io.whozoss.agentos.project

import io.whozoss.agentos.membership.findGuests
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.user.UserService
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The single place that answers "what may this user do in this project".
 *
 * Rights come from [PermissionService] (project relation, namespace ADMIN transitivity, super-admin bypass):
 * a namespace MEMBER with no relation on the project reads nothing of it. A **guest** is a user with a relation on the
 * project and none on its namespace (see [findGuests]): computed, never stored. A guest reads a project but never
 * contributes to it.
 *
 * It injects [ProjectRepository], not [ProjectService], and no case service, so that it closes no dependency cycle.
 */
@Component
class ProjectAccessPolicy(
    private val permissionService: PermissionService,
    private val projectRepository: ProjectRepository,
    private val userService: UserService,
) {
    /** Reads the project: any relation on it, namespace ADMIN, super-admin. */
    fun canRead(
        userId: UUID,
        projectId: UUID,
    ): Boolean = permissionService.hasPermission(userId.toString(), EntityType.PROJECT, projectId.toString(), Action.READ)

    /**
     * Whether the caller learns that [project] exists. A PUBLIC project exists for every member of its namespace. A
     * PRIVATE one exists only for those who administer the namespace (namespace ADMIN, super-admin: [administersNamespace])
     * and for those who hold a direct relation on it ([directRelation], guests included). It says nothing of the
     * content, which [canRead] alone decides.
     */
    fun canSeeExistence(
        project: Project,
        administersNamespace: Boolean,
        directRelation: PermissionRelation?,
    ): Boolean =
        when (project.visibility) {
            ProjectVisibility.PUBLIC -> true
            ProjectVisibility.PRIVATE -> administersNamespace || directRelation != null
        }

    /** Edits the project and manages its members: project ADMIN, namespace ADMIN, super-admin. */
    fun canAdminister(
        userId: UUID,
        projectId: UUID,
    ): Boolean = permissionService.hasPermission(userId.toString(), EntityType.PROJECT, projectId.toString(), Action.WRITE)

    /**
     * Deletes the project: project ADMIN, namespace ADMIN, super-admin. Action DELETE needs ADMIN, like WRITE, so today the
     * two answers agree; the policy keeps them apart so that the day they differ, the delete button follows the server.
     */
    fun canDelete(
        userId: UUID,
        projectId: UUID,
    ): Boolean = permissionService.hasPermission(userId.toString(), EntityType.PROJECT, projectId.toString(), Action.DELETE)

    /** Whether [userId] is a guest of the project: it can be read by them, and they hold no role on its namespace. */
    fun isGuest(
        userId: UUID,
        projectId: UUID,
    ): Boolean = canRead(userId, projectId) && flaggedAsGuest(userId, projectId)

    /** Creates cases and writes files in the project: reads it and is not a guest. */
    fun canContribute(
        userId: UUID,
        projectId: UUID,
    ): Boolean = canRead(userId, projectId) && !flaggedAsGuest(userId, projectId)

    /** The ids among [projectIds] that [userId] reads, in one batch. A super-admin reads them all. */
    fun readableProjectIds(
        userId: UUID,
        projectIds: Collection<UUID>,
    ): Set<UUID> {
        val user = userService.findByIds(listOf(userId)).firstOrNull()
        return when {
            projectIds.isEmpty() || user == null -> emptySet()
            user.isAdmin -> projectIds.toSet()
            else ->
                permissionService
                    .filterVisibleIds(userId.toString(), EntityType.PROJECT, projectIds.map { it.toString() }, Action.READ)
                    .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
                    .toSet()
        }
    }

    private fun flaggedAsGuest(
        userId: UUID,
        projectId: UUID,
    ): Boolean {
        val project = projectRepository.findByIds(listOf(projectId)).firstOrNull()
        val user = userService.findByIds(listOf(userId)).firstOrNull()
        return project != null && user != null && userId in findGuests(project.namespaceId, listOf(user), permissionService)
    }
}
