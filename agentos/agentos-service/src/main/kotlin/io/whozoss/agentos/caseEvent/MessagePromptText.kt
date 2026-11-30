package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.caseEvent.MessageContent

/** First line of a comment of the user on a passage, as an agent reads it. */
internal const val ANNOTATION_HEADER = "[Comment on a passage of an earlier message]"

/**
 * The text of a message as an agent reads it: the comments of the user on passages of earlier messages
 * ([MessageContent.Annotation]) first, in the order they were added, then the text parts joined by [separator].
 *
 * Audio and images have no text here (the transcript of a voice message is its text part). Without any annotation
 * this is exactly the text parts joined by [separator], as before annotations existed.
 *
 * This is the single place where annotations are turned into text: the runtimes ([io.whozoss.agentos.agent]
 * `toSpringAiMessage`), the side questions, the summaries and the case transcripts all go through it.
 */
internal fun List<MessageContent>.promptText(separator: String = "\n"): String {
    val text = filterIsInstance<MessageContent.Text>().joinToString(separator) { it.content }
    val annotations = filterIsInstance<MessageContent.Annotation>()
    if (annotations.isEmpty()) return text
    val comments = annotations.joinToString("\n\n") { it.promptText() }
    return if (text.isBlank()) comments else "$comments\n\n$text"
}

/**
 * One comment: [ANNOTATION_HEADER], the passage as a markdown quote (every line prefixed with `> `), a blank line,
 * then the comment.
 */
internal fun MessageContent.Annotation.promptText(): String {
    val quoted = quote.trim().lines().joinToString("\n") { "> $it".trimEnd() }
    return "$ANNOTATION_HEADER\n$quoted\n\n${comment.trim()}"
}
