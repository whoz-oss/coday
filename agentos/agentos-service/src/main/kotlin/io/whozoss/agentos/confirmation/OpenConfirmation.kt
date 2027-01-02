package io.whozoss.agentos.confirmation

import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import java.util.UUID

/**
 * The tool confirmation the conversation is waiting on: the last [PendingConfirmationEvent] no
 * [ConfirmationResolvedEvent] has closed, or null when nothing is pending.
 *
 * A confirmation is answered by a message that starts an agent turn, posted after it (the agent reads the reply and
 * decides), so this is also what tells the service that such a message is an answer and must be checked.
 */
fun List<CaseEvent>.openConfirmation(): PendingConfirmationEvent? {
    val closed = filterIsInstance<ConfirmationResolvedEvent>().mapTo(mutableSetOf()) { it.pendingEventId }
    return filterIsInstance<PendingConfirmationEvent>().lastOrNull { it.id !in closed }
}

/**
 * The user the run that asked [confirmation] acts for: the principal recorded on it, else (a confirmation recorded
 * before principals existed) the user who acted on the event, else the author of the message that started the turn
 * it belongs to. Null when none of them is a known user.
 */
fun List<CaseEvent>.principalOf(confirmation: PendingConfirmationEvent): UUID? =
    confirmation.principalUserId
        ?: confirmation.actingUserId
        ?: run {
            val index = indexOfFirst { it.id == confirmation.id }.coerceAtLeast(0)
            subList(0, index)
                .filterIsInstance<MessageEvent>()
                .lastOrNull { it.actor.role == ActorRole.USER && it.startsAgentTurn }
                ?.let { message -> message.actingUserId ?: runCatching { UUID.fromString(message.actor.id) }.getOrNull() }
        }
