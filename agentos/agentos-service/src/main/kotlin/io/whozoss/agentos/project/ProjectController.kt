package io.whozoss.agentos.project

import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.membership.findGuests
import io.whozoss.agentos.memory.MemoryFileProvisioner
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.project.MyProjectItem
import io.whozoss.agentos.sdk.api.project.ProjectCreateRequest
import io.whozoss.agentos.sdk.api.project.ProjectDeletionPreview
import io.whozoss.agentos.sdk.api.project.ProjectDto
import io.whozoss.agentos.sdk.api.project.ProjectListItem
import io.whozoss.agentos.sdk.api.project.ProjectUpdateRequest
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * REST API of projects: siloed sub-spaces of a namespace (see `agentos/docs/projects.md`).
 *
 * Authorization:
 * - list of a namespace: Namespace READ. Every member sees every PUBLIC project (name, description, own role) and
 *   whether the content is accessible to them, never the content. A PRIVATE project is listed only to its members, to
 *   the namespace admins and to the super-admins ([ProjectAccessPolicy.canSeeExistence]).
 * - `mine`: any authenticated user, their own direct relations only. It is the entry point of a guest.
 * - one project, update: Project READ / WRITE; READ answers 404 (`@HideOnAccessDenied`) to a user with no relation.
 * - create: Namespace READ. The creator becomes ADMIN of the project.
 * - star, unstar: Project READ. A favorite is the caller's own flag, never shared.
 * - archive, unarchive: Project WRITE (project admin, namespace admin, super-admin). It only changes where the project
 *   is listed.
 * - deletion preview, delete: Project DELETE (project admin, namespace admin, super-admin), see [ProjectDeletionService].
 *
 * Not an implementation of any SDK `*Api` interface: external consumers implement those as Feign clients, and a new
 * abstract method would break them.
 */
@RestController
@RequestMapping("/api/projects", produces = [MediaType.APPLICATION_JSON_VALUE])
class ProjectController(
    private val projectService: ProjectService,
    private val projectAccessPolicy: ProjectAccessPolicy,
    private val namespaceService: NamespaceService,
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val favoriteService: FavoriteService,
    private val projectDeletionService: ProjectDeletionService,
    private val caseService: CaseService,
    /** Creates the empty memory file of a new project. Optional: a controller built without it creates none. */
    private val memoryFileProvisioner: MemoryFileProvisioner? = null,
) {
    @GetMapping
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    fun listByNamespace(
        @RequestParam namespaceId: UUID,
    ): List<ProjectListItem> {
        val caller = userService.getCurrentUser()
        val administersNamespace =
            permissionService.hasPermission(caller.id.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE)
        val direct = projectService.findWithDirectRelation(caller.id)
        val favorites = favoriteService.listFavoriteIds(caller.id.toString(), EntityType.PROJECT)
        val visible =
            projectService
                .findByNamespace(namespaceId)
                .filter { projectAccessPolicy.canSeeExistence(it, administersNamespace, direct[it.id]) }
        // Activity only for the projects whose content the caller reads: a locked public project reveals nothing of it.
        val accessibleIds = visible.filter { administersNamespace || direct[it.id] != null }.map { it.id }
        val lastActivity = caseService.lastModifiedByProject(accessibleIds)
        return visible
            .map { project ->
                val relation = direct[project.id]
                ProjectListItem(
                    id = project.id,
                    namespaceId = project.namespaceId,
                    name = project.name,
                    description = project.description,
                    visibility = project.visibility,
                    role = effectiveRole(administersNamespace, relation),
                    accessible = administersNamespace || relation != null,
                    favorite = project.id.toString() in favorites,
                    archived = project.archived,
                    lastActivityAt = lastActivity[project.id],
                )
            }
    }

    @GetMapping("/mine")
    @PreAuthorize("isAuthenticated()")
    fun listMine(): List<MyProjectItem> {
        val caller = userService.getCurrentUser()
        val direct = projectService.findWithDirectRelation(caller.id)
        val favorites = favoriteService.listFavoriteIds(caller.id.toString(), EntityType.PROJECT)
        val projects = projectService.findByIds(direct.keys)
        val namespaces = namespaceService.findByIds(projects.map { it.namespaceId }.toSet()).associateBy { it.id }
        val guestNamespaceIds =
            projects
                .map { it.namespaceId }
                .toSet()
                .filter { findGuests(it, listOf(caller), permissionService).isNotEmpty() }
                .toSet()
        return projects
            .filter { it.namespaceId in namespaces }
            .sortedWith(compareBy({ namespaces.getValue(it.namespaceId).name.lowercase() }, { it.nameKey }))
            .map { project ->
                MyProjectItem(
                    id = project.id,
                    namespaceId = project.namespaceId,
                    namespaceName = namespaces.getValue(project.namespaceId).name,
                    name = project.name,
                    description = project.description,
                    visibility = project.visibility,
                    role = direct.getValue(project.id).name,
                    guest = project.namespaceId in guestNamespaceIds,
                    favorite = project.id.toString() in favorites,
                    archived = project.archived,
                )
            }
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'Project', 'READ')")
    @HideOnAccessDenied
    fun getById(
        @PathVariable id: UUID,
    ): ProjectDto = toDto(requireProject(id), userService.getCurrentUser().id)

    /**
     * GET /api/projects/{id}/deletion-preview: what deleting the project would remove, to show before asking. Changes
     * nothing. Project DELETE, hidden (404) from anyone who cannot delete it.
     */
    @GetMapping("/{id}/deletion-preview")
    @PreAuthorize("hasPermission(#id, 'Project', 'DELETE')")
    @HideOnAccessDenied
    fun deletionPreview(
        @PathVariable id: UUID,
    ): ProjectDeletionPreview = projectDeletionService.preview(id)

    /**
     * DELETE /api/projects/{id}: deletes the project with its cases, its members and guests and its files. Project DELETE,
     * hidden (404) from anyone who cannot delete it. 409 while a case of the project is running or pending, before
     * anything is written. A second call finishes a delete that failed half-way.
     */
    @DeleteMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'Project', 'DELETE')")
    @HideOnAccessDenied
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(
        @PathVariable id: UUID,
    ) = projectDeletionService.delete(id, userService.getCurrentUser().id)

    /** PUT /api/projects/{id}/star: stars the project for the caller. Reading it is enough, and the flag is the caller's own. */
    @PutMapping("/{id}/star")
    @PreAuthorize("hasPermission(#id, 'Project', 'READ')")
    @HideOnAccessDenied
    @ResponseStatus(HttpStatus.OK)
    fun star(
        @PathVariable id: UUID,
    ) = setFavorite(id, favorite = true)

    /** DELETE /api/projects/{id}/star: removes the project from the caller's starred ones. */
    @DeleteMapping("/{id}/star")
    @PreAuthorize("hasPermission(#id, 'Project', 'READ')")
    @HideOnAccessDenied
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun unstar(
        @PathVariable id: UUID,
    ) = setFavorite(id, favorite = false)

    /**
     * POST /api/projects/{id}/archive: moves the project to the Archives. Project WRITE, like editing it. The project keeps
     * working (cases, files, members, agents) and its name stays taken. Idempotent.
     */
    @PostMapping("/{id}/archive")
    @PreAuthorize("hasPermission(#id, 'Project', 'WRITE')")
    @HideOnAccessDenied
    fun archive(
        @PathVariable id: UUID,
    ): ProjectDto = setArchived(id, archived = true)

    /** POST /api/projects/{id}/unarchive: brings the project back to the main list. Project WRITE. Idempotent. */
    @PostMapping("/{id}/unarchive")
    @PreAuthorize("hasPermission(#id, 'Project', 'WRITE')")
    @HideOnAccessDenied
    fun unarchive(
        @PathVariable id: UUID,
    ): ProjectDto = setArchived(id, archived = false)

    private fun setArchived(
        id: UUID,
        archived: Boolean,
    ): ProjectDto {
        val caller = userService.getCurrentUser()
        return toDto(projectService.setArchived(id, archived, caller.id), caller.id)
    }

    /**
     * The right to star a project is the right to read it (`@PreAuthorize` above), so the favorite store only needs both
     * nodes to exist: false means the user or the project is missing or removed.
     */
    private fun setFavorite(
        id: UUID,
        favorite: Boolean,
    ) {
        val userId = userService.getCurrentUser().id.toString()
        if (!favoriteService.setFavorite(userId, EntityType.PROJECT, id.toString(), favorite)) {
            throw ResourceNotFoundException("Project not found: $id")
        }
        logger.debug { "User $userId ${if (favorite) "starred" else "unstarred"} project $id" }
    }

    /**
     * POST /api/projects — creates a project. Namespace READ is enough: a member creates their own project. The creator
     * is granted ADMIN; unlike a case, a project without an admin is not acceptable for a plain member, so a failed
     * grant removes the project again and the error is rethrown.
     */
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#request.namespaceId, 'Namespace', 'READ')")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(
        @RequestBody request: ProjectCreateRequest,
    ): ProjectDto {
        val caller = userService.getCurrentUser()
        val project =
            projectService.create(
                Project(
                    namespaceId = request.namespaceId,
                    name = request.name,
                    description = request.description,
                    visibility = request.visibility,
                ),
            )
        try {
            permissionService.grantPermission(caller.id.toString(), EntityType.PROJECT, project.id.toString(), PermissionRelation.ADMIN)
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Could not make user ${caller.id} admin of the new project ${project.id}: removing the project" }
            projectService.delete(project.id)
            throw e
        }
        logger.info { "User ${caller.id} created project ${project.id} in namespace ${project.namespaceId}" }
        // Best effort, never blocks: a project without its memory file is a normal state.
        memoryFileProvisioner?.ensureProjectMemory(project.namespaceId, project.id)
        return toDto(project, caller.id, favorite = false)
    }

    @PutMapping("/{id}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#id, 'Project', 'WRITE')")
    @HideOnAccessDenied
    fun update(
        @PathVariable id: UUID,
        @RequestBody request: ProjectUpdateRequest,
    ): ProjectDto {
        val existing = requireProject(id)
        val updated =
            projectService.update(
                existing.copy(
                    name = request.name,
                    description = request.description,
                    visibility = request.visibility ?: existing.visibility,
                ),
            )
        return toDto(updated, userService.getCurrentUser().id)
    }

    private fun requireProject(id: UUID): Project =
        projectService.findById(id) ?: throw ResourceNotFoundException("Project not found: $id")

    private fun toDto(
        project: Project,
        callerId: UUID,
        favorite: Boolean = isFavorite(callerId, project.id),
    ): ProjectDto {
        val canAdminister = projectAccessPolicy.canAdminister(callerId, project.id)
        val canRead = canAdminister || projectAccessPolicy.canRead(callerId, project.id)
        val guest = canRead && projectAccessPolicy.isGuest(callerId, project.id)
        return ProjectDto(
            id = project.id,
            namespaceId = project.namespaceId,
            name = project.name,
            description = project.description,
            visibility = project.visibility,
            created = project.metadata.created,
            modified = project.metadata.modified,
            role =
                when {
                    canAdminister -> PermissionRelation.ADMIN.name
                    canRead -> PermissionRelation.MEMBER.name
                    else -> null
                },
            guest = guest,
            canContribute = canRead && !guest,
            canAdminister = canAdminister,
            canDelete = projectAccessPolicy.canDelete(callerId, project.id),
            favorite = favorite,
            archived = project.archived,
        )
    }

    private fun isFavorite(
        callerId: UUID,
        projectId: UUID,
    ): Boolean = projectId.toString() in favoriteService.listFavoriteIds(callerId.toString(), EntityType.PROJECT)

    /** ADMIN for a namespace admin or super-admin, else the direct relation, if any. */
    private fun effectiveRole(
        administersNamespace: Boolean,
        direct: PermissionRelation?,
    ): String? = if (administersNamespace) PermissionRelation.ADMIN.name else direct?.name

    companion object : KLogging()
}
