package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/**
 * Service for managing CaseEvent entities with business logic.
 *
 * Responsibilities:
 * - Validation of events before persistence
 * - Business rules enforcement (e.g., event ordering, consistency checks)
 * - Coordination with other services if needed
 * - Delegation to repository for persistence
 *
 * This layer separates business logic from pure persistence concerns.
 */
@Service
class CaseEventServiceImpl(
    private val repository: CaseEventRepository,
) : CaseEventService {
    override fun create(entity: CaseEvent): CaseEvent = repository.save(entity)

    override fun update(entity: CaseEvent): CaseEvent = repository.save(entity)

    /**
     * Find multiple events by their IDs.
     */
    override fun findByIds(ids: Collection<UUID>, withRemoved: Boolean): List<CaseEvent> = repository.findByIds(ids, withRemoved)

    /**
     * Find all events belonging to a case, ordered by timestamp.
     */
    override fun findByParent(parentId: UUID): List<CaseEvent> = repository.findByParent(parentId)

    override fun findByParentAfter(
        caseId: UUID,
        after: UUID?,
    ): List<CaseEvent> {
        val events = findByParent(caseId)
        val cursorIndex = after?.let { cursor -> events.indexOfFirst { it.id == cursor } } ?: -1
        return when {
            cursorIndex < 0 -> events
            else -> events.subList(cursorIndex + 1, events.size)
        }
    }

    /**
     * Delete a single event.
     * Future: May need to validate deletion rules (e.g., prevent deletion of certain event types).
     */
    override fun delete(id: UUID): Boolean {
        // Future: Add business logic here
        // - Check if event can be deleted
        // - Emit domain events

        return repository.delete(id)
    }

    /**
     * Delete all events belonging to a parent (case).
     * Useful for cascade deletion when a case is removed.
     */
    override fun deleteByParent(parentId: UUID): Int = repository.deleteByParent(parentId)

    override fun findLastMessageTimestamps(caseIds: Collection<UUID>): Map<UUID, Instant> =
        repository.findLastMessageTimestamps(caseIds)

    override fun searchMessages(
        caseIds: Collection<UUID>,
        term: String,
        maxRows: Int,
    ): List<MessageEvent> = repository.searchMessages(caseIds, term, maxRows)

    override fun deleteFrom(
        caseId: UUID,
        eventId: UUID,
    ): Int = repository.deleteFrom(caseId, eventId)

    override fun hardDelete(
        caseId: UUID,
        eventIds: Collection<UUID>,
    ): Int = repository.hardDelete(caseId, eventIds)

    companion object : KLogging()
}
