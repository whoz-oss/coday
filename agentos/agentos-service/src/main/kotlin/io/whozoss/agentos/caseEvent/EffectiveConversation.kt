package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.util.UUID

/**
 * The conversation as it effectively stands, computed from the ordered event log of a case.
 *
 * The log is append-only: a user who re-runs a message does not delete anything, the new
 * [MessageEvent] carries `rerunOf = X` instead. Walking the log in order, such a message removes from
 * the result built so far X and everything that follows it, then takes its place, and the walk goes on.
 * What lies between X and the re-run (the answers of the agent, the tool calls, the questions, the
 * sub-cases, the orchestration events...) is therefore out of the conversation, and so is X.
 *
 * It works for chained re-runs (re-running a message that was itself a re-run) since each step only
 * looks at the result built so far.
 *
 * When X is not in the result built so far (unknown id, or already cut by an earlier re-run), nothing is
 * removed and the message is simply added: the conversation is already cut before X, or X was never in
 * it. The API refuses that case before it is recorded, so this only protects the replay of a log that
 * should not contain it.
 *
 * This is the single place where this rule lives. It is applied where the history is read to reason on it:
 * the runtime of a case ([io.whozoss.agentos.caseFlow.CaseRuntime.conversation]), which feeds the agents and
 * their tools, and the few services that read a stored history. The SSE stream and the REST listing keep
 * returning the whole log, the clients apply the same rule.
 *
 * Returns the receiver itself when no message re-runs another one (the common case, no copy).
 */
fun List<CaseEvent>.effectiveConversation(): List<CaseEvent> {
    if (none { it.isRerun() }) return this
    val conversation = ArrayList<CaseEvent>(size)
    for (event in this) {
        val target = (event as? MessageEvent)?.takeIf { it.isRerun() }?.rerunOf
        if (target != null) {
            val index = conversation.indexOfLast { it.id == target }
            if (index >= 0) conversation.subList(index, conversation.size).clear()
        }
        conversation.add(event)
    }
    return conversation
}

private fun CaseEvent.isRerun(): Boolean = this is MessageEvent && actor.role == ActorRole.USER && rerunOf != null

/**
 * The ids to hard-delete so that deleting [messageId] from this log does not bring hidden history back.
 *
 * Deleting a plain message removes only that message. Deleting a re-run message R is different: R is what cut the
 * replaced message and everything recorded after it out of the effective conversation, so without R they would come
 * back into it. Those events are invisible today and are deleted with R: the result is [messageId] first, then every
 * event that would be part of the effective conversation without it and is not part of it now. The computation is
 * repeated on what is left until nothing comes back: with chained re-runs, deleting the last one would bring back the
 * previous one, whose own removal would in turn bring back the message it replaced.
 *
 * Pure: reads the log, deletes nothing. The log is the whole ordered log of the case (see [effectiveConversation]).
 */
fun List<CaseEvent>.eventsToDeleteWith(messageId: UUID): List<UUID> {
    val visibleNow = effectiveConversation().mapTo(HashSet()) { it.id }
    val deleted = linkedSetOf(messageId)
    while (true) {
        val comingBack =
            filterNot { it.id in deleted }
                .effectiveConversation()
                .filter { it.id !in visibleNow }
                .map { it.id }
        if (comingBack.isEmpty()) return deleted.toList()
        deleted.addAll(comingBack)
    }
}
