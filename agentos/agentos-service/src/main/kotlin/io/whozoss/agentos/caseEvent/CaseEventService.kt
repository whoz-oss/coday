package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.entity.EntityService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.time.Instant
import java.util.*

/**
 * Service for managing CaseEvent entities.
 *
 * Extends EntityService with no additional methods.
 * Parent type is UUID representing the caseId.
 *
 * Implementation must ensure that findByParent returns events ordered by timestamp (oldest first).
 */
interface CaseEventService : EntityService<CaseEvent, UUID> {
    /**
     * The events of [caseId], in the order of [findByParent], strictly after the event [after].
     *
     * [after] `null`, or an id that is not an event of [caseId] (unknown, or belonging to another case), gives the
     * full list: a client that deduplicates by event id must never lose an event because its cursor went stale.
     * [after] being the last event gives an empty list.
     */
    fun findByParentAfter(
        caseId: UUID,
        after: UUID?,
    ): List<CaseEvent>

    /**
     * Return the timestamp of the most recent message for each of the given [caseIds],
     * as a map of caseId → timestamp.
     *
     * Cases with no messages are absent from the result.
     */
    fun findLastMessageTimestamps(caseIds: Collection<UUID>): Map<UUID, Instant>

    /**
     * The non-removed messages of [caseIds] whose stored content contains [term] (case-insensitive, literal),
     * newest first, at most [maxRows]. See [CaseEventRepository.searchMessages]: the match is on the stored form
     * of the content, so a caller shows only what it checked against the text of the message.
     */
    fun searchMessages(
        caseIds: Collection<UUID>,
        term: String,
        maxRows: Int,
    ): List<MessageEvent>

    /**
     * Soft-delete the event [eventId] of [caseId] and every event after it (rewind).
     *
     * @return the number of events removed, 0 when [eventId] is not an active event of [caseId]
     */
    fun deleteFrom(
        caseId: UUID,
        eventId: UUID,
    ): Int

    /**
     * Physically remove the events [eventIds] of [caseId] (hard delete, unlike every other deletion of events).
     *
     * @return the number of events removed
     */
    fun hardDelete(
        caseId: UUID,
        eventIds: Collection<UUID>,
    ): Int
}
