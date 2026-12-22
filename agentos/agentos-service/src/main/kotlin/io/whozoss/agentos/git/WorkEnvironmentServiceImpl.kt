package io.whozoss.agentos.git

import io.whozoss.agentos.exception.ResourceNotFoundException
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Default [WorkEnvironmentService], delegating persistence to [WorkEnvironmentRepository].
 *
 * Registered only with `agentos.git.workspaces.enabled`.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class WorkEnvironmentServiceImpl(
    private val repository: WorkEnvironmentRepository,
) : WorkEnvironmentService {
    override fun create(entity: WorkEnvironment): WorkEnvironment = repository.save(entity)

    override fun update(entity: WorkEnvironment): WorkEnvironment = repository.save(entity)

    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<WorkEnvironment> = repository.findByIds(ids, withRemoved)

    override fun findByParent(parentId: UUID): List<WorkEnvironment> = repository.findByParent(parentId)

    override fun findActiveById(id: UUID): WorkEnvironment? = repository.findActiveById(id)

    override fun findByStatusIn(
        statuses: Collection<CaseResourceStatus>,
        limit: Int,
        after: WorkEnvironmentCursor?,
    ): List<WorkEnvironment> = repository.findByStatusIn(statuses, limit, after)

    override fun delete(id: UUID): Boolean = repository.delete(id)

    override fun deleteByParent(parentId: UUID): Int = repository.deleteByParent(parentId)

    override fun markStatus(
        id: UUID,
        status: CaseResourceStatus,
        failureReason: String?,
    ): WorkEnvironment {
        val current = repository.findById(id) ?: throw ResourceNotFoundException("Work environment $id not found")
        logger.info { "[WorkEnvironment] $id ${current.status} -> $status" }
        return repository.save(current.copy(status = status, failureReason = failureReason))
    }

    companion object : KLogging()
}
