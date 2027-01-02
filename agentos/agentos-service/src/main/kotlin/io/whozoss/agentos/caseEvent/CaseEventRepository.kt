package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.entity.EntityRepository
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.time.Instant
import java.util.UUID

/**
 * Repository for CaseEvent persistence.
 *
 * Implementation must ensure that findByParent returns events ordered by timestamp (oldest first).
 *
 * Parent type is UUID representing the caseId.
 */
interface CaseEventRepository : EntityRepository<CaseEvent, UUID> {
    /**
     * Return the timestamp of the most recent [io.whozoss.agentos.sdk.caseEvent.MessageEvent]
     * for each of the given [caseIds], as a map of caseId → timestamp.
     *
     * Cases with no messages are absent from the result. The caller should fall back to the
     * case's own creation timestamp for such cases.
     */
    fun findLastMessageTimestamps(caseIds: Collection<UUID>): Map<UUID, Instant>

    /**
     * Search the stored content of the non-removed [io.whozoss.agentos.sdk.caseEvent.MessageEvent]s of [caseIds]
     * for [term], a case-insensitive literal match, newest first, at most [maxRows] of them.
     *
     * The match is made on the stored form of the content (serialised JSON), so the caller must check the hits
     * against the text it shows. Tool outputs and every other event type are never searched. An empty [caseIds]
     * or a blank [term] gives an empty list.
     */
    fun searchMessages(
        caseIds: Collection<UUID>,
        term: String,
        maxRows: Int,
    ): List<MessageEvent>

    /**
     * Soft-delete the active event [eventId] of [caseId] and every active event after it, in the order
     * of [findByParent] (timestamp, then id).
     *
     * @return the number of events removed, or 0 (nothing changed) when [eventId] is not an active
     *   event of [caseId]
     */
    fun deleteFrom(
        caseId: UUID,
        eventId: UUID,
    ): Int

    /**
     * Physically remove the events [eventIds] of [caseId], active or soft-deleted. This is the one non-soft delete of
     * the event store: the nodes and their relationships are gone and cannot be read back, even with `withRemoved`.
     * The feedback attached to these events goes with them. An id that belongs to another case is not touched.
     *
     * @return the number of events removed
     */
    fun hardDelete(
        caseId: UUID,
        eventIds: Collection<UUID>,
    ): Int
}
