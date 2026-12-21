package io.whozoss.agentos.caseFlow

import java.util.UUID

/** What [CaseService.sendChatBridgeMessage] did with a message; everything but [Accepted] and [Duplicate] added nothing. */
sealed interface ChatBridgeSendResult {
    /** Stored and launched; [anchorEventId] is the stored message (or answer): what the reply is read after. */
    data class Accepted(
        val anchorEventId: UUID,
    ) : ChatBridgeSendResult

    /** The event already exists, in [caseId]: it was sent before. Nothing was added or claimed. */
    data class Duplicate(
        val caseId: UUID,
        val eventId: UUID,
    ) : ChatBridgeSendResult

    /** A turn is running, or about to. Nothing was added. */
    data object Busy : ChatBridgeSendResult

    /** The case claims to be running but nothing runs it (e.g. after a restart). Nothing was added. */
    data object Stuck : ChatBridgeSendResult

    /**
     * The case waits for something only the web can settle. [text] is what it waits for, when known, and [agentName] the author
     * of that text. Nothing was added.
     */
    data class Blocked(
        val reason: TurnGuard.Reason,
        val text: String?,
        val agentName: String? = null,
    ) : ChatBridgeSendResult

    /** The case cannot take a message ([reason] is for logs only). Nothing was added. */
    data class Refused(
        val reason: String,
    ) : ChatBridgeSendResult
}
