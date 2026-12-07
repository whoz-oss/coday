package io.whozoss.agentos.agent

import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import java.util.UUID

/**
 * A message the user of a run sent while the agent was working (issue #1785). [id] is the one the client was given,
 * so that the message keeps it once the agent has taken it, and the user can take it back while it waits.
 */
class SteeringMessage(
    val id: UUID,
    val actor: Actor,
    val content: List<MessageContent>,
)

/**
 * The messages waiting for one run of an [AgentSimple], and the user of that run: the tools act with that user's
 * access, so nobody else can steer it.
 *
 * Every operation is atomic: the HTTP threads that offer and remove messages and the run that takes them share the
 * inbox. [closeIfEmpty] is what ends a run, so that a message is either refused or taken, never accepted and forgotten.
 * [claim] is what makes the run commit to the messages that wait: from then on the user can no longer take them back.
 * Messages are kept in memory only: they are lost when the run ends first or the process stops.
 */
class SteeringInbox(
    val userId: UUID,
) {
    private val lock = Any()
    private val waiting = mutableListOf<SteeringMessage>()
    private val claimed = mutableListOf<SteeringMessage>()
    private var closed = false

    /** Queues [message]; false once the inbox is closed. */
    fun offer(message: SteeringMessage): Boolean =
        synchronized(lock) {
            when {
                closed -> false
                else -> waiting.add(message)
            }
        }

    /**
     * Takes back the waiting message [id]; false when it is not waiting any more: the agent has it (taken or
     * claimed), or the run ended.
     */
    fun remove(id: UUID): Boolean = synchronized(lock) { waiting.removeIf { it.id == id } }

    /**
     * Commits the run to the messages that wait: they can no longer be taken back, and [takeAll] gives them first.
     * Answers whether the run holds any message, claimed now or before. A streamed call that ends because of a
     * message must claim it, so that the message cannot vanish before the agent takes it.
     */
    fun claim(): Boolean =
        synchronized(lock) {
            claimed.addAll(waiting)
            waiting.clear()
            claimed.isNotEmpty()
        }

    /** Takes every message: the claimed ones first, then the others, each oldest first. */
    fun takeAll(): List<SteeringMessage> =
        synchronized(lock) {
            (claimed + waiting).also {
                claimed.clear()
                waiting.clear()
            }
        }

    /** Closes the inbox when nothing waits and answers true; otherwise leaves it open and answers false. */
    fun closeIfEmpty(): Boolean =
        synchronized(lock) {
            val empty = claimed.isEmpty() && waiting.isEmpty()
            if (empty) closed = true
            empty
        }

    /** Refuses every message from now on and drops those still waiting. */
    fun close() {
        synchronized(lock) {
            closed = true
            claimed.clear()
            waiting.clear()
        }
    }

    companion object {
        /**
         * Key of the Spring AI tool context under which [AgentSimple] hands its inbox to
         * [io.whozoss.agentos.chat.UsageTrackingChatModel], next to [ToolCallRounds.TOOL_CONTEXT_KEY].
         */
        const val TOOL_CONTEXT_KEY = "agentos.steeringInbox"
    }
}
