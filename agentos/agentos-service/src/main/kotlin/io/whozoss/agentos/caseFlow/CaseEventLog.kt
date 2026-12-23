package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.DefaultCaseEventEmitter
import io.whozoss.agentos.caseEvent.InMemoryCaseEventList
import io.whozoss.agentos.caseEvent.effectiveConversation
import io.whozoss.agentos.orchestration.CaseEventEmitter
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The live journal of a case: its in-memory event log, the SSE flow, the live status, the activity counter and
 * the tools in flight. Published read-only as [CaseLiveView]; the write side is for [CaseRuntime] and the
 * service only.
 *
 * Takes no lock other than the read/write lock of [InMemoryCaseEventList], and does no I/O besides [storeEvent]:
 * live emission never waits on the execution of the case.
 *
 * @param storeEvent persists an event and returns the saved copy (with stable id).
 * @param runningProbe tells whether a turn currently holds the runtime. The flag stays with the runtime, which
 *   guards it together with its admission lock; the log only reads it.
 */
internal class CaseEventLog(
    override val id: UUID,
    override val namespaceId: UUID,
    override val caseCreatedAt: Instant,
    private val storeEvent: (CaseEvent) -> CaseEvent,
    inputEvents: List<CaseEvent> = emptyList(),
    initialStatus: CaseStatus = CaseStatus.CREATED,
    private val emitter: DefaultCaseEventEmitter = DefaultCaseEventEmitter(),
    private val runningProbe: () -> Boolean = { false },
) : CaseLiveView,
    CaseEventEmitter {
    /** The whole log of the case, re-runs included. Read it through [effectiveConversation] to reason on it. */
    private val eventList = InMemoryCaseEventList(inputEvents)

    /** Backs [activityCount]. */
    private val activity = AtomicLong(0)

    /** Backs [isToolRunning]: ids of the tool requests emitted by the current agent run and not answered yet. */
    private val toolsInFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val mutableStatus = MutableStateFlow(initialStatus)

    // -------------------------------------------------------------------------
    // Read side
    // -------------------------------------------------------------------------

    override val events: SharedFlow<CaseEvent> get() = emitter.events

    /** Initialised to the initial status so rehydrated cases start with the persisted status, not CREATED. */
    override val status: StateFlow<CaseStatus> = mutableStatus.asStateFlow()

    override val subscriptionCount: StateFlow<Int> get() = emitter.subscriptionCount

    override val deliveryFailureCount: StateFlow<Long> get() = emitter.deliveryFailureCount

    override val activityCount: Long get() = activity.get()

    override val isToolRunning: Boolean get() = toolsInFlight.isNotEmpty()

    override val isRunning: Boolean get() = runningProbe()

    /**
     * The conversation as it effectively stands: the log without what a re-run of a user message cut off
     * (see [effectiveConversation]). This is the single door through which the runtime, the agents and their
     * tools read the history, so that none of them ever sees a message that was replaced.
     */
    override fun effectiveConversation(): List<CaseEvent> = eventList.getAll().effectiveConversation()

    // -------------------------------------------------------------------------
    // Write side
    // -------------------------------------------------------------------------

    /** Every live emission, stored or not, is activity of the case (see [activityCount]). */
    override fun emit(event: CaseEvent) {
        recordActivity()
        when (event) {
            is ToolRequestEvent -> toolsInFlight.add(event.toolRequestId)
            is ToolResponseEvent -> toolsInFlight.remove(event.toolRequestId)
            else -> Unit
        }
        emitter.emit(event)
    }

    /**
     * Emit an event on the SSE flow without persisting it or adding it to the log. Also used for events already
     * persisted that must not enter the in-memory log (status events, warnings, parent observations).
     */
    fun emitTransient(event: CaseEvent) {
        emit(event)
    }

    /**
     * Persist an event via [storeEvent], then add the saved copy to the log and emit it on the SSE flow.
     * Returns the saved copy.
     */
    fun storeAndEmit(event: CaseEvent): CaseEvent {
        val saved = storeEvent(event)
        eventList.add(saved)
        emit(saved)
        return saved
    }

    /**
     * Publish an event that is already persisted: add it to the log unless an event with its id is already there,
     * then emit it in every case. Never calls [storeEvent].
     */
    fun publishPersisted(event: CaseEvent) {
        eventList.addIfAbsent(event)
        emit(event)
    }

    /** Add events to the in-memory log only: no emission, no activity. */
    fun appendInMemory(events: Collection<CaseEvent>) {
        events.forEach { eventList.add(it) }
    }

    /** Drop the event [eventId] and every later one from the log. Returns the number of events dropped. */
    fun truncateFrom(eventId: UUID): Int = eventList.removeFrom(eventId)

    /** Drop the events [eventIds] from the log. Returns the number of events dropped. */
    fun removeEvents(eventIds: Collection<UUID>): Int = eventList.removeAll(eventIds)

    /** The event [eventId] of the log, or null when it is not there. */
    fun findById(eventId: UUID): CaseEvent? = eventList.getById(eventId)

    /** Persist and broadcast team discussion without changing execution state: it never starts an agent turn. */
    fun publishHumanMessage(
        actor: Actor,
        content: List<MessageContent>,
        sessionContext: Map<String, Any?>? = null,
    ): CaseEvent =
        storeAndEmit(
            MessageEvent(
                caseId = id,
                namespaceId = namespaceId,
                actor = actor,
                content = content,
                sessionContext = sessionContext,
                startsAgentTurn = false,
            ),
        )

    /**
     * Record activity without an event. A delegation relays the activity of the sub-case it waits on
     * to its own case this way, so that a delegation waiting on that case sees it working too.
     */
    fun recordActivity() {
        activity.incrementAndGet()
    }

    /** Forget the tool requests left unanswered by an agent run that ended. */
    fun clearToolsInFlight() {
        toolsInFlight.clear()
    }

    /**
     * In-memory transition only, never persisted here. The runtime is the only writer, from the places it wrote
     * its own state before (under its admission lock for the claims).
     */
    fun setStatus(status: CaseStatus) {
        mutableStatus.value = status
    }
}
