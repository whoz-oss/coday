package io.whozoss.agentos.notification

import io.whozoss.agentos.caseEvent.snippetOf
import io.whozoss.agentos.caseEvent.writtenText
import io.whozoss.agentos.caseFlow.MentionSnippetEraser
import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.util.UUID

/**
 * [MentionSnippetEraser] over the notification store. The stored variables are a compact JSON object, so the snippet is
 * matched as the whole value of the `snippet` key, escaped the way that JSON escaped it: a short message never takes
 * with it a mention whose snippet merely contains its text.
 */
@Component
@ConditionalOnExpression(NOTIFICATION_NEO4J_CONDITION)
class NotificationMentionSnippetEraser(
    private val notifications: NotificationNodeNeo4jRepository,
    private val objectMapper: ObjectMapper,
) : MentionSnippetEraser {
    override fun erase(
        caseId: UUID,
        messages: Collection<List<MessageContent>>,
    ) {
        messages
            .map { snippetOf(it.writtenText("\n")) }
            .filter { it.isNotBlank() }
            .distinct()
            .forEach { snippet ->
                try {
                    // `"snippet":"<text>"`, with the text escaped by the same mapper that wrote it.
                    val needle = "\"snippet\":" + objectMapper.writeValueAsString(snippet)
                    notifications.eraseMentionsQuoting(caseId.toString(), NotificationIds.CASE_MENTION.value, needle)
                } catch (e: Exception) {
                    // The message is already deleted: a notification that cannot be removed is reported, never thrown back.
                    logger.warnSafe(e) { "Could not erase the mention notifications quoting a deleted message of case $caseId" }
                }
            }
    }

    private companion object : KLogging()
}
