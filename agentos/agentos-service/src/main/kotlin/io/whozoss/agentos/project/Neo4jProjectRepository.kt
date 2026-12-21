package io.whozoss.agentos.project

import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.persistence.Neo4jChildLinkService
import mu.KLogging
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Neo4j-backed [ProjectRepository]. A saved project is linked to its namespace by a `BELONGS_TO` edge. */
open class Neo4jProjectRepository(
    private val projectNodeNeo4jRepository: ProjectNodeNeo4jRepository,
    private val childLinkService: Neo4jChildLinkService,
    private val clock: Clock,
) : ProjectRepository {
    override fun save(entity: Project): Project =
        projectNodeNeo4jRepository
            .save(ProjectNode.fromDomain(entity.copy(metadata = entity.metadata.copy(modified = Instant.now(clock)))))
            .also { childLinkService.link("Project", it.id, "Namespace", entity.namespaceId.toString()) }
            .toDomain()
            .also { logger.debug { "[Neo4jProjectRepository] Saved project ${it.id} under namespace ${entity.namespaceId}" } }

    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<Project> =
        projectNodeNeo4jRepository
            .findAllById(ids.map { it.toString() })
            .filter { withRemoved || it.removed != true }
            .map { it.toDomain() }

    override fun findByParent(parentId: UUID): List<Project> =
        projectNodeNeo4jRepository.findActiveByNamespaceId(parentId.toString()).map { it.toDomain() }

    override fun findByName(
        namespaceId: UUID,
        name: String,
    ): Project? =
        projectNodeNeo4jRepository
            .findActiveByNameKey(namespaceId.toString(), Project.nameKeyOf(name))
            .firstOrNull()
            ?.toDomain()

    override fun findWithDirectRelation(userId: UUID): Map<UUID, PermissionRelation> =
        projectNodeNeo4jRepository
            .findDirectRelations(userId.toString())
            .associate { row ->
                val relation = PermissionRelation.valueOf(row["relation"] as String)
                UUID.fromString(row["projectId"] as String) to relation
            }

    override fun delete(id: UUID): Boolean =
        findByIds(listOf(id))
            .firstOrNull()
            ?.let { project -> save(project.copy(metadata = project.metadata.markAsRemoved())) } != null

    @Transactional
    override fun deleteByParent(parentId: UUID): Int {
        val active = projectNodeNeo4jRepository.findActiveByNamespaceId(parentId.toString())
        projectNodeNeo4jRepository.saveAll(active.map { it.copy(removed = true) })
        return active.size
    }

    companion object : KLogging()
}
