package io.whozoss.agentos.agent

import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.time.Instant
import java.util.UUID

/**
 * The messages that the user of a run sends to the agent while it works, until the agent takes them. Only [userId] may
 * send some: the tools of the run act with the access of that user.
 *
 * In memory only: what still waits when a run is stopped or fails is dropped, and the chat gives the text back.
 */
class SteeringInbox(
    val userId: UUID,
) {
    private val waiting = mutableListOf<MessageEvent>()
    private var closed = false

    /** False when the run takes no more messages. */
    @Synchronized
    fun offer(message: MessageEvent): Boolean = !closed && waiting.add(message)

    /** False when [id] does not wait: the agent has it, or the run is over. */
    @Synchronized
    fun remove(id: UUID): Boolean = waiting.removeIf { it.id == id }

    /**
     * Takes what waits. With [closeIfNone], an inbox without any message closes in the same step: a run that ends on
     * this answer can neither lose a message nor accept one.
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
}
