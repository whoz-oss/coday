package io.whozoss.agentos.caseFlow

/**
 * Removes the files a hard-deleted message referenced, so that nothing of the message outlives it. The one kind of file
 * a message owns is its voice recording ([io.whozoss.agentos.sdk.caseEvent.MessageContent.Audio]); the files an agent
 * wrote in the case belong to the case, not to a message.
 *
 * Declared here and implemented next to the file storage, so that the case layer does not depend on it.
 */
interface MessageFileEraser {
    /**
     * Removes the files at [relativePaths] in the exchange of [case]. A file that is already gone is not an error.
     * A path that escapes the exchange, or reaches a reserved entry, is refused and skipped.
     */
    fun erase(
        case: Case,
        relativePaths: Collection<String>,
    )
}
