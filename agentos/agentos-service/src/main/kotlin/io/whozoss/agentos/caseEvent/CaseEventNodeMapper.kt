package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.CaseUpdatedEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageDeletedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseOutcome
import io.whozoss.agentos.sdk.caseEvent.ThinkingEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.ToolSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.run.RunOrigin
import io.whozoss.agentos.sdk.usage.LlmUsage
import java.util.UUID

// Note: fromDomain does NOT set the `case` @Relationship field. The BELONGS_TO
// edge is created separately via Neo4jChildLinkService.link(...) in
// Neo4jCaseEventRepository after the node is saved. This avoids SDN writing
// stub CaseNode properties (empty status/title) onto the existing Case node.

/**
 * Maps between [CaseEvent] domain objects and their [CaseEventNode] graph projections.
 *
 * Centralises all conversion logic so node classes remain pure data holders.
 * Also handles the soft-delete copy via [withRemoved].
 *
 * Receives a [MessageContentSerializer] backed by the application-wide [ObjectMapper]
 * so that [MessageContent] polymorphic (de)serialisation works correctly.
 */
class CaseEventNodeMapper(
    private val serializer: MessageContentSerializer,
) {
    fun toDomain(node: CaseEventNode): CaseEvent =
        when (node) {
            is CaseStatusEventNode -> toDomain(node)
            is WarnEventNode -> toDomain(node)
            is ErrorEventNode -> toDomain(node)
            is AgentSelectedEventNode -> toDomain(node)
            is AgentFinishedEventNode -> toDomain(node)
            is AgentRunningEventNode -> toDomain(node)
            is MessageEventNode -> toDomain(node)
            is ToolRequestEventNode -> toDomain(node)
            is ToolResponseEventNode -> toDomain(node)
            is ThinkingEventNode -> toDomain(node)
            is QuestionEventNode -> toDomain(node)
            is AnswerEventNode -> toDomain(node)
            is IntentionGeneratedEventNode -> toDomain(node)
            is ToolSelectedEventNode -> toDomain(node)
            is TextChunkEventNode -> toDomain(node)
            is SubCaseStartedEventNode -> toDomain(node)
            is SubCaseFinishedEventNode -> toDomain(node)
            is PendingConfirmationEventNode -> toDomain(node)
            is ConfirmationResolvedEventNode -> toDomain(node)
        }

    fun fromDomain(event: CaseEvent): CaseEventNode =
        when (event) {
            is CaseStatusEvent -> fromDomain(event)
            is WarnEvent -> fromDomain(event)
            is ErrorEvent -> fromDomain(event)
            is AgentSelectedEvent -> fromDomain(event)
            is AgentFinishedEvent -> fromDomain(event)
            is AgentRunningEvent -> fromDomain(event)
            is MessageEvent -> fromDomain(event)
            is ToolRequestEvent -> fromDomain(event)
            is ToolResponseEvent -> fromDomain(event)
            is ThinkingEvent -> fromDomain(event)
            is QuestionEvent -> fromDomain(event)
            is AnswerEvent -> fromDomain(event)
            is IntentionGeneratedEvent -> fromDomain(event)
            is ToolSelectedEvent -> fromDomain(event)
            is TextChunkEvent -> fromDomain(event)
            is SubCaseStartedEvent -> fromDomain(event)
            is SubCaseFinishedEvent -> fromDomain(event)
            is PendingConfirmationEvent -> fromDomain(event)
            is ConfirmationResolvedEvent -> fromDomain(event)
            // CaseUpdatedEvent is transient — it must never reach the persistence layer.
            // storeEvent() in CaseServiceImpl skips TransientCaseEvent instances, so this
            // branch is a programming-error guard rather than a reachable path.
            is CaseUpdatedEvent -> error("CaseUpdatedEvent is transient and must not be persisted")
            is MessageDeletedEvent -> error("MessageDeletedEvent is transient and must not be persisted")
        }

    fun withRemoved(
        node: CaseEventNode,
        removed: Boolean?,
    ): CaseEventNode =
        when (node) {
            is CaseStatusEventNode -> {
                CaseStatusEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.status,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is WarnEventNode -> {
                WarnEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.message,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.actingUserId,
                )
            }

            is ErrorEventNode -> {
                ErrorEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.message,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.errorCode,
                    node.httpStatus,
                    node.actingUserId,
                )
            }

            is AgentSelectedEventNode -> {
                AgentSelectedEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.agentId,
                    node.agentName,
                    node.questionId,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is AgentFinishedEventNode -> {
                AgentFinishedEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.agentId,
                    node.agentName,
                    node.llmProvider,
                    node.llmModel,
                    node.usageInputTokens,
                    node.usageOutputTokens,
                    node.usageCacheReadTokens,
                    node.usageCacheWriteTokens,
                    node.usageTotalTokens,
                    node.usageEstimatedCostUsd,
                    node.maxIterationsReached,
                    node.contextTokens,
                    node.contextWindow,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is AgentRunningEventNode -> {
                AgentRunningEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.agentId,
                    node.agentName,
                    node.llmProvider,
                    node.llmModel,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.actingUserId,
                    node.triggeredByEventId,
                    node.runOrigin,
                )
            }

            is MessageEventNode -> {
                MessageEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.actorId,
                    node.actorDisplayName,
                    node.actorRole,
                    node.contentJson,
                    node.contextJson,
                    node.llmProvider,
                    node.llmModel,
                    node.reasoningEffort,
                    node.requestedReasoningEffort,
                    node.rerunOf,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.startsAgentTurn,
                    node.actingUserId,
                )
            }

            is ToolRequestEventNode -> {
                ToolRequestEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.toolRequestId,
                    node.toolName,
                    node.args,
                    node.enrichmentPhasesJson,
                    node.roundId,
                    node.roundText,
                    node.providerCallId,
                    node.agentId,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.actingUserId,
                )
            }

            is ToolResponseEventNode -> {
                ToolResponseEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.toolRequestId,
                    node.toolName,
                    node.outputJson,
                    node.success,
                    node.metadataJson,
                    node.durationMs,
                    node.imagesJson,
                    node.structuredOutputJson,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.actingUserId,
                )
            }

            is ThinkingEventNode -> {
                ThinkingEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is QuestionEventNode -> {
                QuestionEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.agentId,
                    node.agentName,
                    node.question,
                    node.options,
                    node.questionType,
                    node.userId,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.actingUserId,
                )
            }

            is AnswerEventNode -> {
                AnswerEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.questionId,
                    node.actorId,
                    node.actorDisplayName,
                    node.actorRole,
                    node.answer,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is IntentionGeneratedEventNode -> {
                IntentionGeneratedEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.agentId,
                    node.intention,
                    node.toolName,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is ToolSelectedEventNode -> {
                ToolSelectedEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.agentId,
                    node.toolName,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is TextChunkEventNode -> {
                TextChunkEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.chunk,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                )
            }

            is SubCaseStartedEventNode -> SubCaseStartedEventNode(node.id, node.caseId, node.namespaceId, node.timestamp, node.delegationId, node.toolRequestId, node.subCaseId, node.agentName, node.task, node.resumed, node.created, node.createdBy, node.modified, node.modifiedBy, removed)

            is SubCaseFinishedEventNode -> SubCaseFinishedEventNode(node.id, node.caseId, node.namespaceId, node.timestamp, node.delegationId, node.toolRequestId, node.subCaseId, node.agentName, node.outcome, node.errorType, node.created, node.createdBy, node.modified, node.modifiedBy, removed)

            is PendingConfirmationEventNode -> {
                PendingConfirmationEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.toolRequestId,
                    node.toolName,
                    node.inputJson,
                    node.toolConfirmationInstructions,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.principalUserId,
                    node.personalCredential,
                    node.actingUserId,
                )
            }

            is ConfirmationResolvedEventNode -> {
                ConfirmationResolvedEventNode(
                    node.id,
                    node.caseId,
                    node.namespaceId,
                    node.timestamp,
                    node.pendingEventId,
                    node.confirmed,
                    node.resultText,
                    node.created,
                    node.createdBy,
                    node.modified,
                    node.modifiedBy,
                    removed,
                    node.answeredBy,
                    node.actingUserId,
                )
            }
        }

    // ─── toDomain ──────────────────────────────────────────────────────────────────────────────────────

    private fun toDomain(n: CaseStatusEventNode) =
        CaseStatusEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            status = CaseStatus.valueOf(n.status),
        )

    private fun toDomain(n: WarnEventNode) =
        WarnEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            message = n.message,
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    private fun toDomain(n: ErrorEventNode) =
        ErrorEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            message = n.message,
            errorCode = n.errorCode,
            httpStatus = n.httpStatus,
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    private fun toDomain(n: AgentSelectedEventNode) =
        AgentSelectedEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            agentId = UUID.fromString(n.agentId),
            agentName = n.agentName,
            questionId = n.questionId?.let { UUID.fromString(it) },
        )

    private fun toDomain(n: AgentFinishedEventNode) =
        AgentFinishedEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            agentId = UUID.fromString(n.agentId),
            agentName = n.agentName,
            llmProvider = n.llmProvider,
            llmModel = n.llmModel,
            llmUsage =
                if (n.usageTotalTokens != null) {
                    LlmUsage(
                        inputTokens = n.usageInputTokens ?: 0L,
                        outputTokens = n.usageOutputTokens ?: 0L,
                        cacheReadTokens = n.usageCacheReadTokens ?: 0L,
                        cacheWriteTokens = n.usageCacheWriteTokens ?: 0L,
                        totalTokens = n.usageTotalTokens,
                        estimatedCostUsd = n.usageEstimatedCostUsd,
                    )
                } else {
                    null
                },
            maxIterationsReached = n.maxIterationsReached,
            contextTokens = n.contextTokens,
            contextWindow = n.contextWindow,
        )

    private fun toDomain(n: AgentRunningEventNode) =
        AgentRunningEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            agentId = UUID.fromString(n.agentId),
            agentName = n.agentName,
            llmProvider = n.llmProvider,
            llmModel = n.llmModel,
            actingUserId = n.actingUserId?.let(UUID::fromString),
            triggeredByEventId = n.triggeredByEventId?.let(UUID::fromString),
            runOrigin = n.runOrigin?.let { runCatching { RunOrigin.valueOf(it) }.getOrNull() },
        )

    private fun toDomain(n: MessageEventNode) =
        MessageEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            actor = Actor(id = n.actorId, displayName = n.actorDisplayName, role = ActorRole.valueOf(n.actorRole)),
            content = serializer.deserialize(n.contentJson),
            sessionContext = n.contextJson?.let { serializer.deserializeMetadata(it) },
            llmProvider = n.llmProvider,
            llmModel = n.llmModel,
            reasoningEffort = n.reasoningEffort?.let(ReasoningEffort::valueOf),
            requestedReasoningEffort = n.requestedReasoningEffort?.let(ReasoningEffort::valueOf),
            rerunOf = n.rerunOf?.let { UUID.fromString(it) },
            startsAgentTurn = n.startsAgentTurn ?: true,
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    private fun toDomain(n: ToolRequestEventNode) =
        ToolRequestEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            toolRequestId = n.toolRequestId,
            toolName = n.toolName,
            args = n.args,
            enrichmentPhases = n.enrichmentPhasesJson?.let { serializer.deserializeEnrichmentPhases(it) },
            roundId = n.roundId,
            roundText = n.roundText,
            providerCallId = n.providerCallId,
            agentId = n.agentId?.let(UUID::fromString),
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    private fun toDomain(n: ToolResponseEventNode) =
        ToolResponseEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            toolRequestId = n.toolRequestId,
            toolName = n.toolName,
            output = serializer.deserializeSingle(n.outputJson),
            success = n.success,
            durationMs = n.durationMs,
            toolMetadata = n.metadataJson?.let { serializer.deserializeMetadata(it) } ?: emptyMap(),
            images =
                n.imagesJson
                    ?.let { serializer.deserialize(it).filterIsInstance<MessageContent.Image>() }
                    ?: emptyList(),
            structuredOutput = n.structuredOutputJson?.let { serializer.deserializeJsonNode(it) },
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    private fun toDomain(n: ThinkingEventNode) =
        ThinkingEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
        )

    private fun toDomain(n: QuestionEventNode) =
        QuestionEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            agentId = UUID.fromString(n.agentId),
            agentName = n.agentName,
            question = n.question,
            options = n.options?.let { serializer.deserializeStringList(it) },
            questionType =
                try {
                    QuestionType.valueOf(n.questionType)
                } catch (_: Exception) {
                    QuestionType.FREE_TEXT
                },
            userId = n.userId?.let { UUID.fromString(it) },
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    private fun toDomain(n: AnswerEventNode) =
        AnswerEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            questionId = UUID.fromString(n.questionId),
            actor = Actor(id = n.actorId, displayName = n.actorDisplayName, role = ActorRole.valueOf(n.actorRole)),
            answer = n.answer,
        )

    private fun toDomain(n: IntentionGeneratedEventNode) =
        IntentionGeneratedEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            agentId = UUID.fromString(n.agentId),
            intention = n.intention,
            toolName = n.toolName,
        )

    private fun toDomain(n: ToolSelectedEventNode) =
        ToolSelectedEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            agentId = UUID.fromString(n.agentId),
            toolName = n.toolName,
        )

    private fun toDomain(n: TextChunkEventNode) =
        TextChunkEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            chunk = n.chunk,
        )

    private fun toDomain(n: SubCaseStartedEventNode) =
        SubCaseStartedEvent(metadata(n), UUID.fromString(n.namespaceId), UUID.fromString(n.caseId), n.timestamp,
            UUID.fromString(n.delegationId), n.toolRequestId, UUID.fromString(n.subCaseId), n.agentName, n.task, n.resumed)

    private fun toDomain(n: SubCaseFinishedEventNode) =
        SubCaseFinishedEvent(metadata(n), UUID.fromString(n.namespaceId), UUID.fromString(n.caseId), n.timestamp,
            UUID.fromString(n.delegationId), n.toolRequestId, UUID.fromString(n.subCaseId), n.agentName,
            SubCaseOutcome.valueOf(n.outcome), n.errorType)

    private fun toDomain(n: PendingConfirmationEventNode) =
        PendingConfirmationEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            toolRequestId = n.toolRequestId,
            toolName = n.toolName,
            inputJson = n.inputJson,
            toolConfirmationInstructions = n.toolConfirmationInstructions ?: "",
            principalUserId = n.principalUserId?.let(UUID::fromString),
            personalCredential = n.personalCredential ?: false,
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    private fun toDomain(n: ConfirmationResolvedEventNode) =
        ConfirmationResolvedEvent(
            metadata = metadata(n),
            namespaceId = UUID.fromString(n.namespaceId),
            caseId = UUID.fromString(n.caseId),
            timestamp = n.timestamp,
            pendingEventId = UUID.fromString(n.pendingEventId),
            confirmed = n.confirmed,
            resultText = n.resultText,
            answeredBy = n.answeredBy?.let(UUID::fromString),
            actingUserId = n.actingUserId?.let(UUID::fromString),
        )

    // ─── fromDomain ─────────────────────────────────────────────────────────────────────────────────────

    private fun fromDomain(e: CaseStatusEvent) =
        CaseStatusEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            status = e.status.name,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: WarnEvent) =
        WarnEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            message = e.message,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            actingUserId = e.actingUserId?.toString(),
        )

    private fun fromDomain(e: ErrorEvent) =
        ErrorEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            message = e.message,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            errorCode = e.errorCode,
            httpStatus = e.httpStatus,
            actingUserId = e.actingUserId?.toString(),
        )

    private fun fromDomain(e: AgentSelectedEvent) =
        AgentSelectedEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            agentId = e.agentId.toString(),
            agentName = e.agentName,
            questionId = e.questionId?.toString(),
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: AgentFinishedEvent) =
        AgentFinishedEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            agentId = e.agentId.toString(),
            agentName = e.agentName,
            llmProvider = e.llmProvider,
            llmModel = e.llmModel,
            usageInputTokens = e.llmUsage?.inputTokens,
            usageOutputTokens = e.llmUsage?.outputTokens,
            usageCacheReadTokens = e.llmUsage?.cacheReadTokens,
            usageCacheWriteTokens = e.llmUsage?.cacheWriteTokens,
            usageTotalTokens = e.llmUsage?.totalTokens,
            usageEstimatedCostUsd = e.llmUsage?.estimatedCostUsd,
            maxIterationsReached = e.maxIterationsReached,
            contextTokens = e.contextTokens,
            contextWindow = e.contextWindow,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: AgentRunningEvent) =
        AgentRunningEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            agentId = e.agentId.toString(),
            agentName = e.agentName,
            llmProvider = e.llmProvider,
            llmModel = e.llmModel,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            actingUserId = e.actingUserId?.toString(),
            triggeredByEventId = e.triggeredByEventId?.toString(),
            runOrigin = e.runOrigin?.name,
        )

    private fun fromDomain(e: MessageEvent) =
        MessageEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            actorId = e.actor.id,
            actorDisplayName = e.actor.displayName,
            actorRole = e.actor.role.name,
            contentJson = serializer.serialize(e.content),
            contextJson = e.sessionContext?.let { serializer.serializeMetadata(it) },
            llmProvider = e.llmProvider,
            llmModel = e.llmModel,
            reasoningEffort = e.reasoningEffort?.name,
            requestedReasoningEffort = e.requestedReasoningEffort?.name,
            rerunOf = e.rerunOf?.toString(),
            startsAgentTurn = e.startsAgentTurn,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            actingUserId = e.actingUserId?.toString(),
        )

    private fun fromDomain(e: ToolRequestEvent) =
        ToolRequestEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            toolRequestId = e.toolRequestId,
            toolName = e.toolName,
            args = e.args,
            enrichmentPhasesJson = e.enrichmentPhases?.let { serializer.serializeEnrichmentPhases(it) },
            roundId = e.roundId,
            roundText = e.roundText,
            providerCallId = e.providerCallId,
            agentId = e.agentId?.toString(),
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            actingUserId = e.actingUserId?.toString(),
        )

    private fun fromDomain(e: ToolResponseEvent) =
        ToolResponseEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            toolRequestId = e.toolRequestId,
            toolName = e.toolName,
            outputJson = serializer.serializeSingle(e.output),
            success = e.success,
            metadataJson = e.toolMetadata.takeIf { it.isNotEmpty() }?.let { serializer.serializeMetadata(it) },
            durationMs = e.durationMs,
            imagesJson = e.images.takeIf { it.isNotEmpty() }?.let { serializer.serialize(it) },
            structuredOutputJson = e.structuredOutput?.let { serializer.serializeJsonNode(it) },
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            actingUserId = e.actingUserId?.toString(),
        )

    private fun fromDomain(e: ThinkingEvent) =
        ThinkingEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: QuestionEvent) =
        QuestionEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            agentId = e.agentId.toString(),
            agentName = e.agentName,
            question = e.question,
            options = e.options?.let { serializer.serializeStringList(it) },
            questionType = e.questionType.name,
            userId = e.userId?.toString(),
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            actingUserId = e.actingUserId?.toString(),
        )

    private fun fromDomain(e: AnswerEvent) =
        AnswerEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            questionId = e.questionId.toString(),
            actorId = e.actor.id,
            actorDisplayName = e.actor.displayName,
            actorRole = e.actor.role.name,
            answer = e.answer,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: IntentionGeneratedEvent) =
        IntentionGeneratedEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            agentId = e.agentId.toString(),
            intention = e.intention,
            toolName = e.toolName,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: ToolSelectedEvent) =
        ToolSelectedEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            agentId = e.agentId.toString(),
            toolName = e.toolName,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: TextChunkEvent) =
        TextChunkEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            chunk = e.chunk,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
        )

    private fun fromDomain(e: SubCaseStartedEvent) =
        SubCaseStartedEventNode(e.id.toString(), e.caseId.toString(), e.namespaceId.toString(), e.timestamp,
            e.delegationId.toString(), e.toolRequestId, e.subCaseId.toString(), e.agentName, e.task, e.resumed,
            e.metadata.created, e.metadata.createdBy, e.metadata.modified, e.metadata.modifiedBy, e.metadata.removed.takeIf { it })

    private fun fromDomain(e: SubCaseFinishedEvent) =
        SubCaseFinishedEventNode(e.id.toString(), e.caseId.toString(), e.namespaceId.toString(), e.timestamp,
            e.delegationId.toString(), e.toolRequestId, e.subCaseId.toString(), e.agentName, e.outcome.name, e.errorType,
            e.metadata.created, e.metadata.createdBy, e.metadata.modified, e.metadata.modifiedBy, e.metadata.removed.takeIf { it })

    private fun fromDomain(e: PendingConfirmationEvent) =
        PendingConfirmationEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            toolRequestId = e.toolRequestId,
            toolName = e.toolName,
            inputJson = e.inputJson,
            toolConfirmationInstructions = e.toolConfirmationInstructions.ifEmpty { null },
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            principalUserId = e.principalUserId?.toString(),
            personalCredential = e.personalCredential.takeIf { it },
            actingUserId = e.actingUserId?.toString(),
        )

    private fun fromDomain(e: ConfirmationResolvedEvent) =
        ConfirmationResolvedEventNode(
            id = e.id.toString(),
            caseId = e.caseId.toString(),
            namespaceId = e.namespaceId.toString(),
            timestamp = e.timestamp,
            pendingEventId = e.pendingEventId.toString(),
            confirmed = e.confirmed,
            resultText = e.resultText,
            created = e.metadata.created,
            createdBy = e.metadata.createdBy,
            modified = e.metadata.modified,
            modifiedBy = e.metadata.modifiedBy,
            removed = e.metadata.removed.takeIf { it },
            answeredBy = e.answeredBy?.toString(),
            actingUserId = e.actingUserId?.toString(),
        )

    // ─── Shared helper ──────────────────────────────────────────────────────────────────────────────────────

    private fun metadata(n: CaseEventNode) =
        EntityMetadata(
            id = UUID.fromString(n.id),
            created = n.created,
            createdBy = n.createdBy,
            modified = n.modified,
            modifiedBy = n.modifiedBy,
            removed = n.removed ?: false,
        )
}
