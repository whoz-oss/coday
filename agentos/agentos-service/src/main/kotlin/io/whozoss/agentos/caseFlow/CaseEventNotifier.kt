package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseFlow.CaseEventNotifier.Companion.MAX_PARENT_HOPS
import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.notification.NotificationResolver
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.notification.NotificationEntityReference
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.sdk.notification.NotificationTypeId
import mu.KLogging
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * The producer of the agent notifications (`agent.question`, `agent.confirmation_required`, `agent.finished`,
 * `agent.error`), and the one that closes them when the action they ask for is done.
 *
 * It is fed by [CaseServiceImpl], the single persistence path of every case event, once an event is stored: it only
 * publishes an event (type, recipient, entity, semantic variables) and asks the resolver to close a key. It never
 * names a channel and never reads a preference. It does not inject [CaseService], to stay out of the
 * `CaseService -> AgentService -> ... -> plugins` cycle.
 *
 * Who is told: the owner of the run, the user of the last message that started an agent turn in the effective
 * conversation (the identity the runtime runs the agent with), or the person a question is addressed to. Never every
 * member of the case.
 *
 * Bursts collapse through the idempotency key: one `agent.finished` and one `agent.error` per user turn (the key holds
 * the message or the answer that opened the turn), one `agent.question` per question, one
 * `agent.confirmation_required` per pending confirmation.
 *
 * Best effort by design, and cheap: an event that is not one of the six handled returns before any read, and a failure
 * is logged with ids only (never the question, the tool input or the error text) and swallowed, so that a notification
 * can never fail the persistence of an event of a run.
 */
@Component
class CaseEventNotifier(
    private val publisher: NotificationEventPublisher,
    private val resolver: NotificationResolver,
    private val caseRepository: CaseRepository,
    private val objectMapper: ObjectMapper,
) {
    /**
     * Reacts to [event], just stored. [conversation] is the effective conversation as it stood before [event] was
     * added to it (`CaseRuntime.conversationSnapshot()`), empty when the case has no live runtime.
     */
    fun onStored(
        event: CaseEvent,
        conversation: List<CaseEvent>,
    ) {
        if (handles(event)) {
            try {
                when (event) {
                    is QuestionEvent -> onQuestion(event, conversation)
                    is PendingConfirmationEvent -> onConfirmationRequired(event, conversation)
                    is AgentFinishedEvent -> onFinished(event, conversation)
                    is ErrorEvent -> onError(event, conversation)
                    is AnswerEvent -> onAnswer(event, conversation)
                    is ConfirmationResolvedEvent -> resolver.resolve("$CONFIRMATION_KEY:${event.pendingEventId}")
                    else -> Unit
                }
            } catch (e: Exception) {
                // The class only: the message of a failure may quote the content of the event.
                logger.warn { "Could not notify for ${event.type.value} ${event.id} of case ${event.caseId}: ${e::class.simpleName}" }
            }
        }
    }

    private fun onQuestion(
        event: QuestionEvent,
        conversation: List<CaseEvent>,
    ) {
        val recipient = event.userId ?: ownerOf(conversation)
        // The text of an authorization question is a URL with a state: it must not stay 30 days in an inbox.
        if (recipient != null && event.questionType != QuestionType.OAUTH_AUTHORIZE) {
            publish(
                typeId = NotificationIds.AGENT_QUESTION,
                recipient = recipient,
                event = event,
                idempotencyKey = "$QUESTION_KEY:${event.id}",
                initiatorName = event.agentName,
            ) {
                put("sourceEventId", event.id.toString())
                put("agentName", event.agentName)
                put("question", event.question.take(MAX_QUESTION_LENGTH))
                put("questionType", event.questionType.value)
                val options = putArray("options")
                event.options
                    .orEmpty()
                    .take(MAX_OPTIONS)
                    .forEach { options.add(it.take(MAX_OPTION_LENGTH)) }
            }
        }
    }

    private fun onConfirmationRequired(
        event: PendingConfirmationEvent,
        conversation: List<CaseEvent>,
    ) {
        // The confirmation goes to the user the run acts for: they are the one whose account the tool uses.
        val recipient = event.principalUserId ?: ownerOf(conversation)
        if (recipient != null) {
            publish(
                typeId = NotificationIds.AGENT_CONFIRMATION_REQUIRED,
                recipient = recipient,
                event = event,
                idempotencyKey = "$CONFIRMATION_KEY:${event.id}",
                initiatorName = agentNameOf(conversation),
            ) {
                put("sourceEventId", event.id.toString())
                put("toolName", event.toolName)
                put("inputPreview", preview(event.inputJson))
            }
        }
    }

    private fun onFinished(
        event: AgentFinishedEvent,
        conversation: List<CaseEvent>,
    ) {
        val recipient = ownerOf(conversation)
        val anchor = anchorOf(conversation)
        if (recipient != null && anchor != null) {
            publish(
                typeId = NotificationIds.AGENT_FINISHED,
                recipient = recipient,
                event = event,
                idempotencyKey = "$FINISHED_KEY:${event.caseId}:$anchor",
                initiatorName = event.agentName,
                skipSubCase = true,
            ) {
                put("agentName", event.agentName)
            }
        }
    }

    private fun onError(
        event: ErrorEvent,
        conversation: List<CaseEvent>,
    ) {
        val recipient = ownerOf(conversation)
        val anchor = anchorOf(conversation)
        if (recipient != null && anchor != null) {
            val agentName = agentNameOf(conversation)
            publish(
                typeId = NotificationIds.AGENT_ERROR,
                recipient = recipient,
                event = event,
                idempotencyKey = "$ERROR_KEY:${event.caseId}:$anchor",
                initiatorName = agentName,
                skipSubCase = true,
            ) {
                // No error text: it can quote tool output or a secret. The ids and the agent name are enough.
                agentName?.let { put("agentName", it) }
            }
        }
    }

    private fun onAnswer(
        event: AnswerEvent,
        conversation: List<CaseEvent>,
    ) {
        val question = conversation.filterIsInstance<QuestionEvent>().firstOrNull { it.id == event.questionId }
        // Same rule as the runtime (CaseRuntime.findLegitimateAnswerIndex): an answer to a question we cannot see
        // resolves nothing, and an answer of someone else does not close a question addressed to a user.
        val legitimate =
            question != null && (question.userId == null || parseUuid(event.actor.id) == question.userId)
        if (legitimate) resolver.resolve("$QUESTION_KEY:${event.questionId}")
    }

    /** Publishes one notification about [event]; [skipSubCase] drops it when the case is a sub-case. */
    private fun publish(
        typeId: NotificationTypeId,
        recipient: UUID,
        event: CaseEvent,
        idempotencyKey: String,
        initiatorName: String?,
        skipSubCase: Boolean = false,
        extra: ObjectNode.() -> Unit,
    ) {
        val case = caseRepository.findByIds(listOf(event.caseId)).firstOrNull()
        if (case != null && !(skipSubCase && case.parentCaseId != null)) {
            val root = rootOf(case)
            publisher.publish(
                NotificationEvent(
                    typeId = typeId,
                    recipientUserId = recipient,
                    entity = NotificationEntityReference(CASE_ENTITY_TYPE, event.caseId),
                    variables =
                        objectMapper.createObjectNode().apply {
                            put("caseId", event.caseId.toString())
                            put("namespaceId", case.namespaceId.toString())
                            put("caseTitle", case.title)
                            put("rootCaseId", root.id.toString())
                            put("rootCaseTitle", root.title)
                            initiatorName?.let { put("initiatorName", it) }
                            extra()
                        },
                    occurredAt = event.timestamp,
                    idempotencyKey = idempotencyKey,
                ),
            )
        }
    }

    /** The root of the delegation chain of [case], found by walking the parents, at most [MAX_PARENT_HOPS] up. */
    private fun rootOf(case: Case): Case {
        var current = case
        var hops = 0
        while (hops < MAX_PARENT_HOPS) {
            val parentId = current.parentCaseId ?: break
            current = caseRepository.findByIds(listOf(parentId)).firstOrNull() ?: break
            hops++
        }
        return current
    }

    /** The owner of the run: the user of the last message that started an agent turn. */
    private fun ownerOf(conversation: List<CaseEvent>): UUID? =
        conversation
            .filterIsInstance<MessageEvent>()
            .lastOrNull { it.isTurnStart() }
            ?.actor
            ?.id
            ?.let(::parseUuid)

    /** The event that opened the current turn: the last message that started an agent turn, or the last answer. */
    private fun anchorOf(conversation: List<CaseEvent>): UUID? =
        conversation.lastOrNull { (it is MessageEvent && it.isTurnStart()) || it is AnswerEvent }?.id

    private fun agentNameOf(conversation: List<CaseEvent>): String? =
        conversation
            .lastOrNull { it is AgentRunningEvent || it is AgentSelectedEvent }
            ?.let { (it as? AgentRunningEvent)?.agentName ?: (it as? AgentSelectedEvent)?.agentName }

    private fun MessageEvent.isTurnStart() = actor.role == ActorRole.USER && startsAgentTurn

    private fun parseUuid(value: String): UUID? = runCatching { UUID.fromString(value) }.getOrNull()

    private fun preview(inputJson: String): String =
        when {
            inputJson.length > MAX_PREVIEW_LENGTH -> inputJson.take(MAX_PREVIEW_LENGTH) + "\u2026"
            else -> inputJson
        }

    companion object : KLogging() {
        private const val CASE_ENTITY_TYPE = "Case"
        private const val QUESTION_KEY = "agent.question"
        private const val CONFIRMATION_KEY = "agent.confirmation_required"
        private const val FINISHED_KEY = "agent.finished"
        private const val ERROR_KEY = "agent.error"
        private const val MAX_PARENT_HOPS = 10
        private const val MAX_QUESTION_LENGTH = 500
        private const val MAX_OPTIONS = 20
        private const val MAX_OPTION_LENGTH = 200
        private const val MAX_PREVIEW_LENGTH = 160

        /** Whether [event] is one of the six this notifier reacts to: the others are not worth a snapshot of the runtime. */
        fun handles(event: CaseEvent): Boolean =
            event is QuestionEvent ||
                event is PendingConfirmationEvent ||
                event is AgentFinishedEvent ||
                event is ErrorEvent ||
                event is AnswerEvent ||
                event is ConfirmationResolvedEvent
    }
}
