package io.whozoss.agentos.git

import org.springframework.dao.OptimisticLockingFailureException
import java.util.UUID

/**
 * Minimal in-memory [WorkEnvironmentService] for the provisioning tests.
 *
 * Versions rows like the Neo4j repository does: writing a copy read before a newer write fails.
 */
class InMemoryWorkEnvironmentService : WorkEnvironmentService {
    private val rows = mutableMapOf<UUID, WorkEnvironment>()

    override fun create(entity: WorkEnvironment): WorkEnvironment = store(entity)

    override fun update(entity: WorkEnvironment): WorkEnvironment = store(entity)

    private fun store(entity: WorkEnvironment): WorkEnvironment {
        val stored = rows[entity.id]
        if (stored != null && stored.metadata.version != entity.metadata.version) {
            throw OptimisticLockingFailureException("Work environment ${entity.id} was written since version ${entity.metadata.version}")
        }
        val next = (stored?.metadata?.version ?: -1) + 1
        return entity.copy(metadata = entity.metadata.copy(version = next)).also { rows[it.id] = it }
    }

    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<WorkEnvironment> = ids.mapNotNull { rows[it] }.filter { withRemoved || !it.metadata.removed }

    override fun findByParent(parentId: UUID): List<WorkEnvironment> = rows.values.filter { it.namespaceId == parentId }

    override fun findActiveById(id: UUID): WorkEnvironment? = rows[id]?.takeIf { !it.metadata.removed }

    override fun findByStatusIn(
        statuses: Collection<CaseResourceStatus>,
        limit: Int,
        after: WorkEnvironmentCursor?,
    ): List<WorkEnvironment> =
        rows.values
            .filter { !it.metadata.removed && it.status in statuses }
            .filter { after == null || it.metadata.created > after.created ||
                (it.metadata.created == after.created && it.id.toString() > after.id.toString()) }
            .sortedWith(compareBy({ it.metadata.created }, { it.id.toString() }))
            .take(limit)

    override fun delete(id: UUID): Boolean =
        rows[id]?.let { store(it.copy(metadata = it.metadata.copy(removed = true))); true } ?: false

    override fun deleteByParent(parentId: UUID): Int = findByParent(parentId).count { delete(it.id) }

    override fun markStatus(
        id: UUID,
        status: CaseResourceStatus,
        failureReason: String?,
    ): WorkEnvironment {
        val current = requireNotNull(rows[id]) { "work environment $id not found" }
        return store(current.copy(status = status, failureReason = failureReason))
    }
}
