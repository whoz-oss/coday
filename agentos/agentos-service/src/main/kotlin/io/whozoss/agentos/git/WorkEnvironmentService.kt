package io.whozoss.agentos.git

import io.whozoss.agentos.entity.EntityService
import java.util.UUID

/**
 * Business operations over [WorkEnvironment].
 *
 * No REST controller yet: an environment is internal state, surfaced to clients through the case's workspace
 * view.
 */
interface WorkEnvironmentService : EntityService<WorkEnvironment, UUID> {
    /** The active environment [id], or null when there is none (an ordinary case, or a removed environment). */
    fun findActiveById(id: UUID): WorkEnvironment?

    /** Active environments ordered by creation time and ID, strictly after [after], capped by [limit]. */
    fun findByStatusIn(
        statuses: Collection<CaseResourceStatus>,
        limit: Int,
        after: WorkEnvironmentCursor? = null,
    ): List<WorkEnvironment>

    /**
     * Record progress of a preparation attempt, re-reading the row before writing it back.
     *
     * Writers hold the environment's lock, and the row's version refuses a write based on an older read,
     * so a concurrent write fails instead of being lost.
     */
    fun markStatus(
        id: UUID,
        status: CaseResourceStatus,
        failureReason: String? = null,
    ): WorkEnvironment
}
