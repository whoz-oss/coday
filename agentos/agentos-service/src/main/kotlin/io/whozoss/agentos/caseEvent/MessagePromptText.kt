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
 * This file is the only place where annotations are turned into text: the runtimes ([io.whozoss.agentos.agent]
 * `toSpringAiMessage`), the reply to a tool confirmation, the side questions and the case transcripts go through
 * this function, the case summaries through [summaryText].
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

/** Longest start of a passage that a summary input quotes, in characters. */
internal const val SUMMARY_QUOTE_CHARS = 200

/**
 * The text of a message for the input of a case summary: its text parts first, joined by a space as before, then
 * each comment on a passage on one line, `(comment on "<start of the passage>": <comment>)`.
 *
 * The summary cuts each message to a few hundred characters, and a passage repeats an answer the summary reads
 * anyway: only the start of the passage is kept, after the text, so that a long passage never pushes out what the
 * user wrote.
 */
internal fun List<MessageContent>.summaryText(): String {
    val text = filterIsInstance<MessageContent.Text>().joinToString(" ") { it.content }
    val comments =
        filterIsInstance<MessageContent.Annotation>().joinToString(" ") { annotation ->
            "(comment on \"${annotation.quote.oneLine().cut(SUMMARY_QUOTE_CHARS)}\": ${annotation.comment.oneLine()})"
        }
    return listOf(text, comments).filter { it.isNotBlank() }.joinToString(" ")
}

/**
 * What the user wrote in a message, joined by [separator]: its text parts and the comments it carries, without the
 * passages they quote (those are the words of an earlier message). For what reads the user's own words, such as the
 * language they write in or the people they name.
 */
internal fun List<MessageContent>.writtenText(separator: String = " "): String =
    mapNotNull {
        when (it) {
            is MessageContent.Text -> it.content
            is MessageContent.Annotation -> it.comment
            else -> null
        }
    }.joinToString(separator)

private fun String.oneLine(): String = trim().replace(Regex("\\s+"), " ")

/** [this] cut to [max] characters (code points, so that an emoji is never split), an ellipsis marking the cut. */
private fun String.cut(max: Int): String =
    if (codePointCount(0, length) <= max) this else substring(0, offsetByCodePoints(0, max - 1)) + "…"
