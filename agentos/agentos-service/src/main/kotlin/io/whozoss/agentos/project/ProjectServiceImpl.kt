package io.whozoss.agentos.project

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionRelation
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

@Service
class ProjectServiceImpl(
    private val projectRepository: ProjectRepository,
    private val namespaceService: NamespaceService,
) : ProjectService {
    override fun create(entity: Project): Project {
        val normalized = normalize(entity)
        // Unknown namespace: 404, not a dangling project.
        namespaceService.findById(normalized.namespaceId)
            ?: throw ResourceNotFoundException("Namespace not found: ${normalized.namespaceId}")
        requireNameFree(normalized)
        return projectRepository.save(normalized).also { logger.info { "Project ${it.id} created in namespace ${it.namespaceId}" } }
    }

    override fun update(entity: Project): Project {
        val normalized = normalize(entity)
        requireNameFree(normalized)
        return projectRepository.save(normalized)
    }

    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<Project> = projectRepository.findByIds(ids, withRemoved)

    override fun findByParent(parentId: UUID): List<Project> = findByNamespace(parentId)

    override fun findByNamespace(namespaceId: UUID): List<Project> =
        projectRepository.findByParent(namespaceId).sortedBy { it.nameKey }

    override fun findWithDirectRelation(userId: UUID): Map<UUID, PermissionRelation> =
        projectRepository.findWithDirectRelation(userId)

    override fun delete(id: UUID): Boolean = projectRepository.delete(id)

    override fun setArchived(
        id: UUID,
        archived: Boolean,
        callerId: UUID,
    ): Project {
        val project = findById(id) ?: throw ResourceNotFoundException("Project not found: $id")
        return when {
            project.archived == archived -> project
            archived ->
                projectRepository
                    .save(project.copy(archivedAt = Instant.now(), archivedBy = callerId.toString()))
                    .also { logger.info { "User $callerId archived project ${it.id}" } }
            else ->
                projectRepository
                    .save(project.copy(archivedAt = null, archivedBy = null))
                    .also { logger.info { "User $callerId unarchived project ${it.id}" } }
        }
    }

    override fun deleteByParent(parentId: UUID): Int = projectRepository.deleteByParent(parentId)

    /** The project with its name trimmed and its blank description dropped, or 400 when a rule is broken. */
    private fun normalize(project: Project): Project {
        val name = project.name.trim()
        if (name.isEmpty() || name.length > ProjectService.MAX_NAME_LENGTH) {
            throw BadRequestException("The name of a project is required and has at most ${ProjectService.MAX_NAME_LENGTH} characters")
        }
        val description = project.description?.trim()?.takeIf { it.isNotEmpty() }
        if (description != null && description.length > ProjectService.MAX_DESCRIPTION_LENGTH) {
            throw BadRequestException("The description of a project has at most ${ProjectService.MAX_DESCRIPTION_LENGTH} characters")
        }
        return project.copy(name = name, description = description)
    }

    /**
     * 409 when another non-removed project of the namespace has the same name, ignoring case. The message is generic on
     * purpose: the other project may be private, and the caller may not be allowed to know it exists.
     */
    private fun requireNameFree(project: Project) {
        val sameName = projectRepository.findByName(project.namespaceId, project.name)
        if (sameName != null && sameName.id != project.id) {
            throw ConflictException(NAME_NOT_AVAILABLE_MESSAGE)
        }
    }

    companion object : KLogging() {
        const val NAME_NOT_AVAILABLE_MESSAGE = "This project name is not available in this namespace"
    }
}
