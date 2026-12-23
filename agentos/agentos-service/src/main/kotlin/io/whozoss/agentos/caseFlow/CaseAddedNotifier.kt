package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.user.User
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.UUID

/**
 * The producer of the `case.added` notification: tells each user who was newly added to a case.
 *
 * It only publishes an event (type, recipient, entity, semantic variables). It never names a channel and never reads a
 * preference: that is the publisher's business. It does not inject [CaseService], because the `casePlugin` sharing
 * service uses it and must not close the `CaseService -> AgentService -> ToolRegistryService -> plugins` cycle.
 *
 * Best-effort by design: a failure to notify is logged and swallowed, so that a permission grant that already
 * committed is never reported as failed because of an alert.
 */
@Component
class CaseAddedNotifier(
    private val publisher: NotificationEventPublisher,
    private val objectMapper: ObjectMapper,
) {
    /**
     * Notifies every user of [added] except [initiator]. [added] holds only users who were not on the case before the
     * operation: a role change is not an addition, nor is a revocation, and the caller filters them out.
     *
     * [operationId] distinguishes two additions of the same user to the same case (added, removed, added again); a
     * retry of one operation reuses it, which is what makes the publication idempotent.
     */
    fun notifyAdded(
        case: Case,
        initiator: User,
        added: Map<UUID, PermissionRelation>,
        operationId: UUID = UUID.randomUUID(),
    ) {
        val initiatorName = initiatorName(initiator)
        added.filterKeys { it != initiator.id }.forEach { (userId, role) ->
            try {
                publisher.publish(
                    NotificationEvent(
                        typeId = NotificationIds.CASE_ADDED,
                        recipientUserId = userId,
                        entity = NotificationEntityReference(CASE_ENTITY_TYPE, case.id),
                        variables =
                            objectMapper.createObjectNode().apply {
                                put("caseId", case.id.toString())
                                put("namespaceId", case.namespaceId.toString())
                                put("caseTitle", case.title)
                                put("role", role.name)
                                put("initiatorUserId", initiator.id.toString())
                                put("initiatorName", initiatorName)
                            },
                        occurredAt = Instant.now(),
                        idempotencyKey = "case.added:${case.id}:$userId:$operationId",
                    ),
                )
            } catch (e: Exception) {
                // Ids only: the case title and the names stay out of the logs, the throwable included.
                logger.warnSafe(e) { "Could not notify user $userId of being added to case ${case.id}" }
            }
        }
    }

    private fun initiatorName(initiator: User): String =
        listOfNotNull(initiator.firstname, initiator.lastname)
            .joinToString(" ")
            .trim()
            .ifBlank { initiator.email.ifBlank { initiator.externalId } }

    companion object : KLogging() {
        private const val CASE_ENTITY_TYPE = "Case"
    }
}
