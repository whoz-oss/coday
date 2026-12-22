package io.whozoss.agentos.git

import mu.KLogging
import org.springframework.data.repository.findByIdOrNull
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Neo4j-backed implementation of [WorkEnvironmentRepository].
 *
 * Writes are `@Transactional` so a node and its `ActiveWorkEnvironment` label land together.
 */
open class Neo4jWorkEnvironmentRepository(
    private val neo4jRepository: WorkEnvironmentNodeNeo4jRepository,
) : WorkEnvironmentRepository {
    @Transactional
    open override fun save(entity: WorkEnvironment): WorkEnvironment =
        neo4jRepository
            .save(WorkEnvironmentNode.fromDomain(entity))
            .also { saved ->
                if (entity.metadata.removed) neo4jRepository.setInactive(saved.id) else neo4jRepository.setActive(saved.id)
            }.toDomain()

    @Transactional(readOnly = true)
    open override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<WorkEnvironment> =
        neo4jRepository
            .findAllById(ids.map { it.toString() })
            .filter { withRemoved || it.removed != true }
            .map { it.toDomain() }

    @Transactional(readOnly = true)
    open override fun findByParent(parentId: UUID): List<WorkEnvironment> =
        neo4jRepository
            .findActiveByNamespaceId(parentId.toString())
            .map { it.toDomain() }

    @Transactional(readOnly = true)
    open override fun findActiveById(id: UUID): WorkEnvironment? =
        neo4jRepository
            .findActiveById(id.toString())
            ?.toDomain()

    @Transactional(readOnly = true)
    open override fun findByStatusIn(
        statuses: Collection<CaseResourceStatus>,
        limit: Int,
        after: WorkEnvironmentCursor?,
    ): List<WorkEnvironment> {
        val names = statuses.map { it.name }
        return when (after) {
            null -> neo4jRepository.findActiveByStatusIn(names, limit)
            else -> neo4jRepository.findActiveByStatusInAfter(names, limit, after.created, after.id.toString())
        }.map { it.toDomain() }
    }

    @Transactional
    open override fun delete(id: UUID): Boolean =
        neo4jRepository
            .findByIdOrNull(id.toString())
            ?.takeIf { it.removed != true }
            ?.let { node ->
                neo4jRepository.save(node.copy(removed = true))
                neo4jRepository.setInactive(node.id)
                logger.debug { "[Neo4jWorkEnvironmentRepository] Soft-deleted work environment $id" }
                true
            } ?: false

    @Transactional
    open override fun deleteByParent(parentId: UUID): Int {
        val active = neo4jRepository.findActiveByNamespaceId(parentId.toString())
        neo4jRepository.saveAll(active.map { it.copy(removed = true) })
        neo4jRepository.setInactiveByNamespaceId(parentId.toString())
        return active.size
    }

    companion object : KLogging()
}
