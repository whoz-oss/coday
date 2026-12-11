package io.whozoss.agentos.project

import io.whozoss.agentos.entity.InMemoryEntityRepository
import io.whozoss.agentos.permissions.PermissionRelation
import java.util.UUID

/** Test-only in-memory implementation of [ProjectRepository]. */
class InMemoryProjectRepository : ProjectRepository {
    private val delegate =
        InMemoryEntityRepository<Project, UUID>(
            parentIdExtractor = { it.namespaceId },
            comparator = compareBy { it.nameKey },
        )

    /** The direct relations a test declares: user id to (project id to relation). */
    val relations: MutableMap<UUID, MutableMap<UUID, PermissionRelation>> = mutableMapOf()

    override fun save(entity: Project) = delegate.save(entity)

    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ) = delegate.findByIds(ids, withRemoved)

    override fun findByParent(parentId: UUID) = delegate.findByParent(parentId)

    override fun delete(id: UUID) = delegate.delete(id)

    override fun deleteByParent(parentId: UUID) = delegate.deleteByParent(parentId)

    override fun findByName(
        namespaceId: UUID,
        name: String,
    ): Project? = delegate.findByParent(namespaceId).firstOrNull { it.nameKey == Project.nameKeyOf(name) }

    override fun findWithDirectRelation(userId: UUID): Map<UUID, PermissionRelation> =
        relations[userId].orEmpty().filterKeys { id -> delegate.findByIds(listOf(id)).isNotEmpty() }
}
