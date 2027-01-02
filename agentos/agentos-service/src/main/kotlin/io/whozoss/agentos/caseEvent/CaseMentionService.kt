package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.UUID

/**
 * Turns the `@handle` of a message of a shared case into a `case.mention` notification for the person it names.
 *
 * The handle of a member is the one the composer inserts when the author picks them in the `@` list, see [mentionHandleOf].
 * Only members of the case can be mentioned, so a notified person can always open the case. The author is never
 * notified of their own message. Two members with the same handle are both notified. The handle [ALL_MENTION_HANDLE]
 * (`@all`) names every member of the case but the author, once each.
 *
 * It only publishes an event (type, recipient, entity, semantic variables): the channels, the preferences and the
 * stream wake-up are the publisher's business.
 *
 * Best effort: a failure to resolve the members, or to notify one of them, is logged with ids only and never fails the
 * message that was just posted.
 */
@Component
class CaseMentionService(
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val publisher: NotificationEventPublisher,
    private val caseRepository: CaseRepository,
    private val objectMapper: ObjectMapper,
) {
    /**
     * Publishes a `case.mention` for each member of [caseId] named in [content] by the author [author].
     *
     * [ignoring] is a name that is not a person even if it looks like a handle, the agent the message is addressed to.
     */
    fun notifyMentions(
        caseId: UUID,
        namespaceId: UUID,
        author: Actor,
        content: List<MessageContent>,
        ignoring: String? = null,
    ) {
        // The comments on passages name people too; the passages themselves are quotes of earlier messages.
        val text = content.writtenText("\n")
        val mentioned = mentionedHandles(text)
        // Computed before [ignoring] is removed: an agent named `all` that is addressed does not cancel the broadcast.
        val everyone = ALL_MENTION_HANDLE in mentioned
        val handles = mentioned - setOfNotNull(ignoring?.lowercase())
        if (everyone || handles.isNotEmpty()) {
            runCatching {
                val caseTitle =
                    caseRepository
                        .findByIds(listOf(caseId))
                        .firstOrNull()
                        ?.title
                        .orEmpty()
                val snippet = snippetOf(text)
                val byName = author.displayName.ifBlank { author.id }
                // One id per call: two messages naming the same person are two notifications.
                val operationId = UUID.randomUUID()
                resolveMembers(caseId, EntityType.CASE, permissionService, userService)
                    .filter {
                        !it.id
                            .toString()
                            .equals(author.id, ignoreCase = true) && (everyone || mentionHandleOf(it).lowercase() in handles)
                    }.forEach { member ->
                        notify(member.id, caseId, namespaceId, caseTitle, author, byName, snippet, operationId)
                    }
            }.onFailure { logger.warnSafe(it) { "Could not resolve the mentions of a message of case $caseId" } }
        }
    }

    /** One mention, caught on its own so that a failing member does not stop the others. */
    private fun notify(
        recipientId: UUID,
        caseId: UUID,
        namespaceId: UUID,
        caseTitle: String,
        author: Actor,
        byName: String,
        snippet: String,
        operationId: UUID,
    ) {
        try {
            publisher.publish(
                NotificationEvent(
                    typeId = NotificationIds.CASE_MENTION,
                    recipientUserId = recipientId,
                    entity = NotificationEntityReference(CASE_ENTITY_TYPE, caseId),
                    variables =
                        objectMapper.createObjectNode().apply {
                            put("caseId", caseId.toString())
                            put("namespaceId", namespaceId.toString())
                            put("caseTitle", caseTitle)
                            put("rootCaseId", caseId.toString())
                            put("rootCaseTitle", caseTitle)
                            put("byUserId", author.id)
                            put("byName", byName)
                            put("initiatorName", byName)
                            put("snippet", snippet)
                        },
                    occurredAt = Instant.now(),
                    idempotencyKey = "case.mention:$caseId:$recipientId:$operationId",
                ),
            )
        } catch (e: Exception) {
            // Ids only: the snippet and the names stay out of the logs, the throwable included.
            logger.warnSafe(e) { "Could not notify user $recipientId of a mention in case $caseId" }
        }
    }

    companion object : KLogging() {
        const val MAX_SNIPPET_LENGTH = 200
        private const val CASE_ENTITY_TYPE = "Case"
    }
}

private val MENTION = Regex("""(?:^|\s)@([^\s@]+)""")
private val WHITESPACE_OR_AT = Regex("[\\s@]+")
private val TRAILING_PUNCTUATION = charArrayOf('.', ',', ';', ':', '!', '?', ')')

/**
 * The handles named in [text], lowercase: a word that starts with `@` at the start of the text or after whitespace, so
 * that an email address is not a mention, without the punctuation that ends a sentence.
 */
internal fun mentionedHandles(text: String): Set<String> =
    MENTION
        .findAll(text)
        .map { it.groupValues[1].trimEnd(*TRAILING_PUNCTUATION).lowercase() }
        .filter { it.isNotEmpty() }
        .toSet()

/**
 * The handle that names every member of a case (`@all`), lowercase. Keep it identical to `ALL_MENTION_HANDLE` of the
 * Angular client (`member-mention.ts`); `AgentConfigNameRule` reserves it so that no agent can be named like it.
 */
internal const val ALL_MENTION_HANDLE = "all"

/**
 * What the composer inserts after the `@` for [member]: the email before its `@`, else the name, else the email,
 * else the external id, without whitespace or `@`, else the user id. Keep it identical to `memberHandle` of the
 * Angular client (`member-mention.ts`).
 */
internal fun mentionHandleOf(member: MemberItem): String {
    val label =
        listOfNotNull(member.firstname, member.lastname)
            .joinToString(" ")
            .trim()
            .ifBlank { member.email.ifBlank { member.externalId } }
    val raw = member.email.substringBefore('@').ifBlank { label }
    return raw.replace(WHITESPACE_OR_AT, "").ifBlank { member.id.toString() }
}

internal fun snippetOf(text: String): String = text.trim().replace(Regex("\\s+"), " ").take(CaseMentionService.MAX_SNIPPET_LENGTH)
