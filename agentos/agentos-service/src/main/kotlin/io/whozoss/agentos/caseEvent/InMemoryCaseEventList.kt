package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.orchestration.CaseEventList
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import mu.KLogging
import java.util.*
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Thread-safe in-memory implementation of [CaseEventList].
 *
 * Maintains events sorted by timestamp for efficient chronological access
 * and an ID index for O(1) lookups.
 *
 * Thread safety: a [ReentrantReadWriteLock] allows concurrent reads while
 * serializing writes. This is important because [add] may be called from
 * the HTTP thread concurrently with [getAll] being called from the coroutine
 * running the turn (both go through the case's event log).
 */
class InMemoryCaseEventList(
    inputEvents: List<CaseEvent> = emptyList(),
) : CaseEventList {
    private val lock = ReentrantReadWriteLock()
    private val events = inputEvents.sortedBy { it.timestamp }.toMutableList()
    private val eventsById = inputEvents.associateBy { it.id }.toMutableMap()

    /**
     * Add an event, maintaining chronological (timestamp-ascending) order.
     * Uses binary search for O(log n) index discovery; equal-timestamp events are appended
     * after existing ones (stable insertion order).
     */
    override fun add(event: CaseEvent): Unit =
        lock.write {
            events.insertChronologically(event)
            eventsById[event.id] = event
            logger.debug { "[Case ${event.caseId}] Event added: ${event::class.simpleName}" }
        }

    /** Adds [event] unless an event with its id is already there, atomically. Returns true when it was added. */
    fun addIfAbsent(event: CaseEvent): Boolean =
        lock.write {
            when {
                eventsById.containsKey(event.id) -> {
                    false
                }

                else -> {
                    events.insertChronologically(event)
                    eventsById[event.id] = event
                    true
                }
            }
        }

    override fun getAll(): List<CaseEvent> = lock.read { events.toList() }

    override fun getById(id: UUID): CaseEvent? = lock.read { eventsById[id] }

    override fun removeFrom(eventId: UUID): Int =
        lock.write {
            val index = events.indexOfFirst { it.id == eventId }
            if (index < 0) return@write 0
            val tail = events.subList(index, events.size)
            tail.forEach { eventsById.remove(it.id) }
            val removed = tail.size
            tail.clear()
            removed
        }

    override fun removeAll(eventIds: Collection<UUID>): Int =
        lock.write {
            val ids = eventIds.toSet()
            val removed = events.size
            events.removeAll { it.id in ids }
            ids.forEach { eventsById.remove(it) }
            removed - events.size
        }

    companion object : KLogging()
}
