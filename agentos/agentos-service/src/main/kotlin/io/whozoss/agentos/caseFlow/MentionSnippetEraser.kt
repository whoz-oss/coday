package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.sdk.caseEvent.MessageContent
import java.util.UUID

/**
 * Removes the notifications that quote a hard-deleted message. A mention notification carries a snippet of the message
 * that mentioned someone, and nothing links it to the message by id: it is found again by recomputing the snippet from
 * the text of the deleted message.
 *
 * Declared here and implemented next to the notifications, so that the case layer does not depend on them.
 */
interface MentionSnippetEraser {
    /** Removes the mention notifications of [caseId] whose snippet is the one of one of [messages] (their contents). */
    fun erase(
        caseId: UUID,
        messages: Collection<List<MessageContent>>,
    )
}
