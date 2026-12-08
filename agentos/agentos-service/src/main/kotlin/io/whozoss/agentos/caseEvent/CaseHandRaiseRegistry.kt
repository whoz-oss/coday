package io.whozoss.agentos.caseEvent

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.filter
import org.springframework.stereotype.Component
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A hand an invited agent has raised in a case: it spotted a risk, a contradiction or a blind spot that the people
 * of the case may want to hear about.
 *
 * [basedOnEventId] is the last event of the conversation the observer had read when it raised the hand, for the
 * traceability of the decision. It is not shown to clients.
 */
data class HandRaise(
    val agentName: String,
    val reason: String,
    val raisedAt: Instant,
    val basedOnEventId: UUID? = null,
)

/**
 * A hand a person dismissed, remembered so that the observer does not raise the same objection again at once.
 *
 * [dismissedAt] starts the cooldown of the agent: until the discussion has moved on by a few messages after it, the
 * agent cannot raise a new hand at all, whatever the wording the model would use
 * ([io.whozoss.agentos.caseFlow.CaseConfigProperties.roomObserverDismissCooldownMessages]).
 */
data class DismissedHandRaise(
    val agentName: String,
    val reason: String,
    val dismissedAt: Instant = Instant.now(),
)

/**
 * Which agents have their hand raised in which case, process-local.
 * [io.whozoss.agentos.caseFlow.CaseRoomObserverService] writes it; the SSE stream and the room controller read it.
 *
 * Like [CasePresenceRegistry], nothing is persisted: a raised hand is an ephemeral suggestion that is worth nothing
 * after a restart, when the observer will form a new opinion at the next turn.
 *
 * Besides the active hands, it remembers the last [MAX_DISMISSED] hands people dismissed in each case, so that the
 * observer does not raise the same point again right after a click on Dismiss.
 *
 * Every operation on a case is atomic. A change is announced on [changes] only when what the clients see (who has
 * a hand up, and why) really changed.
 */
@Component
class CaseHandRaiseRegistry {
    /** What is known of one case: active hands by agent name, in raising order, and the dismissed ones, oldest first. */
    private data class State(
        val hands: Map<String, HandRaise> = emptyMap(),
        val dismissed: List<DismissedHandRaise> = emptyList(),
    ) {
        val isEmpty get() = hands.isEmpty() && dismissed.isEmpty()
    }

    private val states = ConcurrentHashMap<UUID, State>()

    /**
     * The id of every case whose hands just changed. A burst that overflows the buffer only drops the oldest
     * signals: a listener reads [list] when it is woken up, so a later signal still carries the final state.
     */
    private val changed =
        MutableSharedFlow<UUID>(
            replay = 0,
            extraBufferCapacity = CHANGE_BUFFER_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )

    /** The hands raised in [caseId], oldest first. */
    fun list(caseId: UUID): List<HandRaise> = states[caseId]?.hands?.values?.sortedBy { it.raisedAt }.orEmpty()

    /** The hands dismissed in [caseId] that the observer must not raise again, oldest first. */
    fun dismissedOf(caseId: UUID): List<DismissedHandRaise> = states[caseId]?.dismissed.orEmpty()

    /**
     * Replaces the hands raised in [caseId] with [hands] (the last one wins when an agent appears twice). The change
     * is announced only when who raised a hand, or why, differs from what was there.
     */
    fun replaceAll(
        caseId: UUID,
        hands: List<HandRaise>,
    ) {
        var visibleChange = false
        states.compute(caseId) { _, current ->
            val before = current ?: State()
            val after = before.copy(hands = hands.associateBy { it.agentName })
            visibleChange = before.hands.visible() != after.hands.visible()
            after.takeUnless { it.isEmpty }
        }
        if (visibleChange) changed.tryEmit(caseId)
    }

    /**
     * Lowers the hand of the agent named [agentName] (whatever the case of the name) in [caseId] and returns it, or
     * null when it was not raised.
     *
     * With [recordDismissal] the hand is remembered as dismissed (a person declined it). Without, it is simply
     * lowered (a person gave the floor to the agent, or addressed it, so the hand was answered, not ignored).
     */
    fun dismiss(
        caseId: UUID,
        agentName: String,
        recordDismissal: Boolean = true,
    ): HandRaise? {
        var removed: HandRaise? = null
        states.compute(caseId) { _, current ->
            val before = current ?: return@compute null
            val key = before.hands.keys.firstOrNull { it.equals(agentName, ignoreCase = true) }
            val hand = key?.let { before.hands[it] } ?: return@compute before
            removed = hand
            val dismissed =
                if (recordDismissal) {
                    // The same point dismissed again is moved to the end, with the time of the new dismissal.
                    val sameAgain = { it: DismissedHandRaise ->
                        it.agentName.equals(hand.agentName, ignoreCase = true) && it.reason.equals(hand.reason, ignoreCase = true)
                    }
                    (before.dismissed.filterNot(sameAgain) + DismissedHandRaise(hand.agentName, hand.reason))
                        .takeLast(MAX_DISMISSED)
                } else {
                    before.dismissed
                }
            State(before.hands - key, dismissed).takeUnless { it.isEmpty }
        }
        if (removed != null) changed.tryEmit(caseId)
        return removed
    }

    /**
     * Lowers the hand of the agent named [agentName] (whatever the case of the name) in [caseId], as answered rather
     * than dismissed, if it is raised. Does nothing otherwise.
     */
    fun dismissIfRaised(
        caseId: UUID,
        agentName: String,
    ) {
        dismiss(caseId, agentName, recordDismissal = false)
    }

    /**
     * Keeps, in [caseId], only what concerns [allowedAgentNames]: the hands and the dismissed hands of the agents that
     * left the room are dropped. Announced when a hand was dropped.
     */
    fun retainAgents(
        caseId: UUID,
        allowedAgentNames: Set<String>,
    ) {
        var handDropped = false
        states.compute(caseId) { _, current ->
            val before = current ?: return@compute null
            val after =
                State(
                    hands = before.hands.filterKeys { it in allowedAgentNames },
                    dismissed = before.dismissed.filter { it.agentName in allowedAgentNames },
                )
            handDropped = after.hands.size != before.hands.size
            after.takeUnless { it.isEmpty }
        }
        if (handDropped) changed.tryEmit(caseId)
    }

    /**
     * Forgets everything about [caseId], the active hands and the dismissed ones: the case was killed, deleted or
     * rewound. Announced when a hand was up.
     */
    fun clear(caseId: UUID) {
        val before = states.remove(caseId)
        if (before != null && before.hands.isNotEmpty()) changed.tryEmit(caseId)
    }

    /** Emits [caseId] each time the hands of that case change, and nothing for the other cases. */
    fun changes(caseId: UUID): Flow<UUID> = changed.filter { it == caseId }

    /** What clients see of the hands: who, and why. The raising time is kept when a hand survives, so it is not a change. */
    private fun Map<String, HandRaise>.visible() = mapValues { it.value.reason }

    companion object {
        /** Dismissed hands remembered per case; the oldest is forgotten first. */
        const val MAX_DISMISSED = 10
        private const val CHANGE_BUFFER_CAPACITY = 64
    }
}
