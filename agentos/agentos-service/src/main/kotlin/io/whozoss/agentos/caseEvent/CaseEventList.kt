package io.whozoss.agentos.orchestration

import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import java.util.*

/**
 * Interface for maintaining an ordered list of case events in memory.
 * This is NOT a persistence layer - it's a runtime data structure.
 * For persistence, use ICaseEventService.save().
 */
interface CaseEventList {
    /**
     * Add an event to the list, maintaining chronological order (sorted by timestamp).
     */
    fun add(event: CaseEvent)

    /** Adds [event] unless an event with the same id is already present. Returns true when added. */
    fun addIfAbsent(event: CaseEvent): Boolean

    /**
     * Get all events in the list (read-only view).
     */
    fun getAll(): List<CaseEvent>

    /**
     * Get an event by its ID.
     * @return The event if found, null otherwise.
     */
    fun getById(id: UUID): CaseEvent?
}
