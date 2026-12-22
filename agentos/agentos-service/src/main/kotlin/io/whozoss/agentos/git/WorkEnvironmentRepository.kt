package io.whozoss.agentos.git

import io.whozoss.agentos.entity.EntityRepository
import java.util.UUID

/**
 * Persistence for [WorkEnvironment].
 *
 * [findByParent] lists a namespace's environments; the per-environment lookup is [findActiveById], which is the
 * read every equipped code path uses (`findByIds` also answers for removed rows when asked).
 */
interface WorkEnvironmentRepository : EntityRepository<WorkEnvironment, UUID> {
    /** The active environment [id], or null when there is none or it was removed. */
    fun findActiveById(id: UUID): WorkEnvironment?

    /** Active environments ordered by creation time and ID, strictly after [after], capped by [limit]. */
    fun findByStatusIn(
        statuses: Collection<CaseResourceStatus>,
        limit: Int,
        after: WorkEnvironmentCursor? = null,
    ): List<WorkEnvironment>
}
