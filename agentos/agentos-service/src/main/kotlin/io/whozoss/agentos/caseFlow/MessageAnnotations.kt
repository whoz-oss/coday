package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.sdk.api.case.AddMessageRequest
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.util.UUID

/** Most comments a single message carries. */
internal const val MAX_ANNOTATIONS_PER_MESSAGE = 50

/** Longest passage a comment is about, in characters. */
internal const val MAX_ANNOTATION_QUOTE_CHARS = 10_000

/** Longest comment, in characters. */
internal const val MAX_ANNOTATION_COMMENT_CHARS = 10_000

/**
 * The parts of the message that [this] request posts: its comments on passages first, in their order, then its
 * text. A message that carries comments may have no text: a blank text is then left out. Without comments the text
 * is the only part, even when blank, as before comments existed.
 */
internal fun AddMessageRequest.toMessageContent(): List<MessageContent> {
    val comments =
        annotations.orEmpty().map {
            MessageContent.Annotation(eventId = it.eventId, quote = it.quote, comment = it.comment)
        }
    return if (comments.isNotEmpty() && content.isBlank()) comments else comments + MessageContent.Text(content)
}

/**
 * Checks the comments on passages ([MessageContent.Annotation]) that a message carries in [content], and throws a
 * [BadRequestException] at the first one that is refused:
 * - an answer to a question ([answerToEventId]) or a re-run ([rerunOf]) cannot carry new ones: an answer is stored as
 *   its text only, and a re-run keeps the parts of the message it replaces;
 * - at most [MAX_ANNOTATIONS_PER_MESSAGE] of them;
 * - each one has a passage and a comment that are not blank and fit in [MAX_ANNOTATION_QUOTE_CHARS] /
 *   [MAX_ANNOTATION_COMMENT_CHARS];
 * - each one is about a message that is part of [conversation], the effective conversation of the case, read once
 *   and only when there are comments: a message of another case, a message taken out by a rewind and one cut out by
 *   a re-run (still in the log, no longer in the conversation the agent reads) are refused alike.
 *
 * The passage is not looked for in the text of the message: it is the text the user selected in the rendered
 * message, which differs from its markdown source.
 */
internal fun validateAnnotations(
    content: List<MessageContent>,
    answerToEventId: UUID?,
    rerunOf: UUID?,
    conversation: () -> List<CaseEvent>,
) {
    val annotations = content.filterIsInstance<MessageContent.Annotation>()
    if (annotations.isEmpty()) return
    when {
        answerToEventId != null ->
            throw BadRequestException("An answer to a question cannot carry comments on passages")
        rerunOf != null -> throw BadRequestException("A re-run message cannot carry comments on passages")
        annotations.size > MAX_ANNOTATIONS_PER_MESSAGE ->
            throw BadRequestException("A message carries at most $MAX_ANNOTATIONS_PER_MESSAGE comments on passages")
    }
    for (annotation in annotations) {
        when {
            annotation.quote.isBlank() -> throw BadRequestException("A comment must be about a passage")
            annotation.comment.isBlank() -> throw BadRequestException("A comment on a passage cannot be empty")
            annotation.quote.length > MAX_ANNOTATION_QUOTE_CHARS ->
                throw BadRequestException("A commented passage is at most $MAX_ANNOTATION_QUOTE_CHARS characters long")
            annotation.comment.length > MAX_ANNOTATION_COMMENT_CHARS ->
                throw BadRequestException("A comment is at most $MAX_ANNOTATION_COMMENT_CHARS characters long")
        }
    }
    val messages = conversation().filterIsInstance<MessageEvent>().mapTo(HashSet()) { it.id }
    annotations.firstOrNull { it.eventId !in messages }?.let {
        throw BadRequestException("Message ${it.eventId} is not part of the conversation of this case")
    }
}
