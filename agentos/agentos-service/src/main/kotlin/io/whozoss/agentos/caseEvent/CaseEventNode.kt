package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.caseFlow.CaseNode
import org.springframework.data.neo4j.core.schema.Id
import org.springframework.data.neo4j.core.schema.Node
import org.springframework.data.neo4j.core.schema.Relationship
import org.springframework.data.neo4j.core.schema.Relationship.Direction.OUTGOING
import java.time.Instant

/**
 * Base SDN entity for all [io.whozoss.agentos.sdk.caseEvent.CaseEvent] node projections.
 *
 * Carries the `@Node("CaseEvent")` primary label, the `@Id`, and all shared
 * audit/routing properties. Subclasses declare only their own subtype-specific
 * fields — they do NOT redeclare the shared properties, which would cause SDN
 * to report duplicate property definitions.
 *
 * Stored as a `(:CaseEvent)-[:BELONGS_TO]->(:Case)` edge. [caseId] is kept as a
 * plain scalar property alongside the [case] relationship field: [findActiveByCaseId]
 * filters on the scalar, while the graph edge is written on save and is available
 * for traversal. [toDomain] reads from the scalar.
 *
 * [case] is a nullable `var` so SDN can call the primary constructor before
 * injecting the @Relationship field via property injection.
 *
 * Sealed so [CaseEventNodeMapper] `when` expressions are exhaustive.
 * Node classes are pure data holders; all conversion is in [CaseEventNodeMapper].
 */
@Node("CaseEvent")
sealed class CaseEventNode(
    @Id open val id: String = "",
    open val caseId: String = "",
    open val namespaceId: String = "",
    open val timestamp: Instant = Instant.EPOCH,
    open val created: Instant = Instant.now(),
    open val createdBy: String? = null,
    open val modified: Instant = Instant.now(),
    open val modifiedBy: String? = null,
    open val removed: Boolean? = null,
) {
    @Relationship(type = "BELONGS_TO", direction = OUTGOING)
    var case: CaseNode? = null
}

@Node("CaseStatusEvent")
class CaseStatusEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val status: String,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("WarnEvent")
class WarnEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val message: String,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.WarnEvent.actingUserId]; null on nodes that pre-date it. */
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("ErrorEvent")
class ErrorEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val message: String,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    val errorCode: String? = null,
    val httpStatus: Int? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ErrorEvent.actingUserId]; null on nodes that pre-date it. */
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("AgentSelectedEvent")
class AgentSelectedEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val agentId: String,
    val agentName: String,
    /** UUID of the answered question that this selection resumes, when applicable. */
    val questionId: String? = null,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("AgentFinishedEvent")
class AgentFinishedEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val agentId: String,
    val agentName: String,
    val llmProvider: String? = null,
    val llmModel: String? = null,
    // LlmUsage fields stored flat — null when tracking is not configured.
    val usageInputTokens: Long? = null,
    val usageOutputTokens: Long? = null,
    val usageCacheReadTokens: Long? = null,
    val usageCacheWriteTokens: Long? = null,
    val usageTotalTokens: Long? = null,
    val usageEstimatedCostUsd: Double? = null,
    val maxIterationsReached: Int? = null,
    /** Context size of the last LLM call of the run; null on nodes persisted before this property existed. */
    val contextTokens: Long? = null,
    /** Context window of the model that ran; null when not configured or on older nodes. */
    val contextWindow: Long? = null,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("AgentRunningEvent")
class AgentRunningEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val agentId: String,
    val agentName: String,
    val llmProvider: String? = null,
    val llmModel: String? = null,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent.actingUserId]; null on nodes that pre-date it. */
    val actingUserId: String? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent.triggeredByEventId]; null on nodes that pre-date it. */
    val triggeredByEventId: String? = null,
    /** Enum name of [io.whozoss.agentos.sdk.run.RunOrigin]; null on nodes that pre-date it. */
    val runOrigin: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("MessageEvent")
class MessageEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val actorId: String,
    val actorDisplayName: String,
    val actorRole: String,
    /** JSON-serialised [List]<[io.whozoss.agentos.sdk.caseEvent.MessageContent]> */
    val contentJson: String,
    /**
     * JSON-serialised [Map]<[String],[Any?]> of opaque application context at send time,
     * or null when no context was provided.
     */
    val contextJson: String? = null,
    val llmProvider: String? = null,
    val llmModel: String? = null,
    /** Enum name of the [io.whozoss.agentos.sdk.aiProvider.ReasoningEffort] the agent ran with. */
    val reasoningEffort: String? = null,
    /** Enum name of the [io.whozoss.agentos.sdk.aiProvider.ReasoningEffort] asked, before the provider's limits. */
    val requestedReasoningEffort: String? = null,
    /** Id of the user message this one re-runs, null for a regular message (see MessageEvent.rerunOf). */
    val rerunOf: String? = null,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** Null on historical nodes means legacy invocation. */
    val startsAgentTurn: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.MessageEvent.actingUserId]; null on nodes that pre-date it. */
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("ToolRequestEvent")
class ToolRequestEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val toolRequestId: String,
    val toolName: String,
    val args: String?,
    /**
     * JSON-serialised [List]<[io.whozoss.agentos.sdk.tool.EnrichmentPhaseTrace]>, or null
     * when the tool had no enrichment phases. Stored as a nullable string for backward
     * compatibility with existing nodes that pre-date this field.
     */
    val enrichmentPhasesJson: String? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent.roundId]; null on nodes that pre-date it. */
    val roundId: String? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent.roundText]; null on nodes that pre-date it. */
    val roundText: String? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent.providerCallId]; null on nodes that pre-date it. */
    val providerCallId: String? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent.agentId]; null on nodes that pre-date it. */
    val agentId: String? = null,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent.actingUserId]; null on nodes that pre-date it. */
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("ToolResponseEvent")
class ToolResponseEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val toolRequestId: String,
    val toolName: String,
    /** JSON-serialised [io.whozoss.agentos.sdk.caseEvent.MessageContent] */
    val outputJson: String,
    val success: Boolean = true,
    /**
     * JSON-serialised [Map]<[String], [Any?]> of opaque tool metadata, or null when the tool
     * produced no metadata. Stored as a nullable string for backward compatibility with
     * existing nodes that pre-date this field.
     */
    val metadataJson: String? = null,
    val durationMs: Long? = null,
    /**
     * JSON-serialised [List]<[io.whozoss.agentos.sdk.caseEvent.MessageContent.Image]> of images
     * produced by the tool, or null when the tool produced no image. Stored as a nullable
     * string for backward compatibility with existing nodes that pre-date this field.
     */
    val imagesJson: String? = null,
    /**
     * Raw JSON string of the structured output produced by the tool, or null when the tool
     * is text-only. Stored as a nullable string for backward compatibility with existing
     * nodes that pre-date this field.
     */
    val structuredOutputJson: String? = null,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent.actingUserId]; null on nodes that pre-date it. */
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("ThinkingEvent")
class ThinkingEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("QuestionEvent")
class QuestionEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val agentId: String,
    val agentName: String,
    val question: String,
    /** JSON-serialised [List]<[String]>?, null when no options */
    val options: String? = null,
    /**
     * Stored as a String for forward compatibility. Defaults to "FREE_TEXT" so that
     * existing nodes written before this field was introduced deserialise correctly.
     */
    val questionType: String = "FREE_TEXT",
    /**
     * UUID of the specific user this question is directed at, or null when addressed
     * to any user of the case. Null default ensures backward compat with existing nodes.
     */
    val userId: String? = null,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.QuestionEvent.actingUserId]; null on nodes that pre-date it. */
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("AnswerEvent")
class AnswerEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val questionId: String,
    val actorId: String,
    val actorDisplayName: String,
    val actorRole: String,
    val answer: String,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("IntentionGeneratedEvent")
class IntentionGeneratedEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val agentId: String,
    val intention: String,
    /** Name of the tool selected in the same LLM call that produced [intention]. Default empty for backward compat. */
    val toolName: String = "",
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("ToolSelectedEvent")
class ToolSelectedEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val agentId: String,
    val toolName: String,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("TextChunkEvent")
class TextChunkEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val chunk: String,
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("SubCaseStartedEvent")
class SubCaseStartedEventNode(
    id: String, caseId: String, namespaceId: String, timestamp: Instant,
    val delegationId: String, val toolRequestId: String, val subCaseId: String,
    val agentName: String, val task: String, val resumed: Boolean,
    created: Instant = Instant.now(), createdBy: String? = null, modified: Instant = Instant.now(), modifiedBy: String? = null, removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("SubCaseFinishedEvent")
class SubCaseFinishedEventNode(
    id: String, caseId: String, namespaceId: String, timestamp: Instant,
    val delegationId: String, val toolRequestId: String, val subCaseId: String,
    val agentName: String, val outcome: String, val errorType: String? = null,
    created: Instant = Instant.now(), createdBy: String? = null, modified: Instant = Instant.now(), modifiedBy: String? = null, removed: Boolean? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("PendingConfirmationEvent")
class PendingConfirmationEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val toolRequestId: String,
    val toolName: String,
    val inputJson: String,
    val toolConfirmationInstructions: String? = "",
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent.principalUserId]; null on nodes that pre-date it. */
    val principalUserId: String? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent.personalCredential]; null on nodes that pre-date it. */
    val personalCredential: Boolean? = null,
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)

@Node("ConfirmationResolvedEvent")
class ConfirmationResolvedEventNode(
    id: String,
    caseId: String,
    namespaceId: String,
    timestamp: Instant,
    val pendingEventId: String,
    val confirmed: Boolean,
    /** Textual result of executeWithJson / onRejected, injected into the LLM history. */
    val resultText: String = "",
    created: Instant = Instant.now(),
    createdBy: String? = null,
    modified: Instant = Instant.now(),
    modifiedBy: String? = null,
    removed: Boolean? = null,
    /** See [io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent.answeredBy]; null on nodes that pre-date it. */
    val answeredBy: String? = null,
    val actingUserId: String? = null,
) : CaseEventNode(id, caseId, namespaceId, timestamp, created, createdBy, modified, modifiedBy, removed)
