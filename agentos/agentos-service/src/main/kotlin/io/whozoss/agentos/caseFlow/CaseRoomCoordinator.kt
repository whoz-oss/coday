package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.CaseHandRaiseRegistry
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.util.UUID

/**
 * Everything [CaseServiceImpl] knows about the room of a case (the observer, the raised hands, the guests).
 * Each dependency is optional: without it the matching reaction does nothing.
 */
internal class CaseRoomCoordinator(
    private val observer: CaseRoomObserverService?,
    private val handRaises: CaseHandRaiseRegistry?,
    private val guestPolicy: CaseGuestPolicy?,
) : TurnSettledHook {
    /**
     * Wakes the observer for a team message of [actor] when it is worth it: the case has invited agents, and the
     * sender is not a guest. Each look of the observer is a model call that nobody meters, so a guest, who holds no
     * Case WRITE and cannot start an agent turn, must not be able to trigger them; a case without a room has nothing
     * to observe. Does nothing when [case] is null.
     */
    fun onHumanMessage(
        case: Case?,
        actor: Actor,
    ) {
        val userId = runCatching { UUID.fromString(actor.id) }.getOrNull()
        when {
            observer == null || case == null || case.invitedAgentNames.isEmpty() || userId == null -> Unit
            guestPolicy?.isGuest(userId, case.id) != true -> observer.onHumanMessage(case.id)
        }
    }

    /**
     * A turn starts: the observer stops looking, and the agent the message names ([addressedAgentName]), if it had its
     * hand up, has been answered.
     */
    fun onTurnStarting(
        caseId: UUID,
        addressedAgentName: String?,
    ) {
        observer?.cancel(caseId)
        addressedAgentName?.let { handRaises?.dismissIfRaised(caseId, it) }
    }

    /** The turn of [agentName] is certain to start: its hand is lowered as answered, not as dismissed. */
    fun onFloorGiven(
        caseId: UUID,
        agentName: String,
    ) {
        handRaises?.dismissIfRaised(caseId, agentName)
    }

    /** The observer must not fire in the middle of a turn; the hands are left as they are. */
    fun cancelObserver(caseId: UUID) {
        observer?.cancel(caseId)
    }

    /**
     * The hands up may be about the message that is gone: they are lowered, and the pending look of the observer is
     * dropped. The dismissed hands are kept, as the people still declined those points.
     */
    fun onMessageDeleted(caseId: UUID) {
        observer?.cancel(caseId)
        handRaises?.replaceAll(caseId, emptyList())
    }

    /** Drops what the room of [caseId] holds: the pending evaluation of its observer and the hands raised. */
    fun forget(caseId: UUID) {
        observer?.cancel(caseId)
        handRaises?.clear(caseId)
    }

    /**
     * Tells the observer of the room that the agent that just ended its turn has spoken, so that it looks at the
     * discussion at once, without letting that agent raise its hand about its own message. Only for a case that has
     * invited agents, and only when the turn that just ended was an agent turn.
     */
    override fun onTurnSettled(
        case: Case,
        effectiveEvents: List<CaseEvent>,
        liveView: CaseLiveView,
    ) {
        when {
            observer == null || case.invitedAgentNames.isEmpty() -> Unit
            else -> lastFinishedAgentOfLastTurn(effectiveEvents)?.let { observer.onAgentTurnFinished(case.id, it.agentName) }
        }
    }

    private fun lastFinishedAgentOfLastTurn(events: List<CaseEvent>): AgentFinishedEvent? {
        val lastTurnStart = events.indexOfLast { it is MessageEvent && it.actor.role == ActorRole.USER && it.startsAgentTurn }
        return events.drop(lastTurnStart + 1).filterIsInstance<AgentFinishedEvent>().lastOrNull()
    }
}
