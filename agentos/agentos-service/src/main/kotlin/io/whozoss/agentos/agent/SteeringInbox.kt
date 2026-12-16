package io.whozoss.agentos.agent

import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.time.Instant
import java.util.UUID

/**
 * The messages that the user of a turn sends to its agents while they work, until one takes them. Only [userId] may
 * send some: the tools of the turn act with the access of that user.
 *
 * In memory only: what still waits when a turn is stopped, an agent fails or asks a question is dropped, and the chat
 * gives the text back.
 */
class SteeringInbox(
    val userId: UUID,
) {
    private val waiting = mutableListOf<MessageEvent>()
    private var closed = false

    /** False when the turn takes no more messages. */
    @Synchronized
    fun offer(message: MessageEvent): Boolean {
        if (!closed && waiting.size >= MAX_WAITING) throw ConflictException("$MAX_WAITING messages already wait for the agent")
        return !closed && waiting.add(message)
    }

    /** False when [id] does not wait: an agent has it, or the turn is over. */
    @Synchronized
    fun remove(id: UUID): Boolean = waiting.removeIf { it.id == id }

    /**
     * Takes what waits. With [closeIfNone], an inbox without any message closes in the same step: a turn that ends then
     * can neither lose a message nor accept one.
     */
    @Synchronized
    fun take(closeIfNone: Boolean = false): List<MessageEvent> {
        if (closeIfNone && waiting.isEmpty()) closed = true
        // The log of a case is sorted by timestamp: the messages belong where the agent reads them.
        val now = Instant.now()
        return waiting
            .mapIndexed { index, message -> message.copy(timestamp = now.plusNanos((index + 1) * 1_000L)) }
            .also { waiting.clear() }
    }

    /** Refuses every later message, and gives those that wait. */
    @Synchronized
    fun close(): List<MessageEvent> {
        closed = true
        return take()
    }

    companion object {
        /** Bounds what a turn keeps in memory. */
        const val MAX_WAITING = 20
    }
}
