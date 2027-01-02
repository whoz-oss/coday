package io.whozoss.agentos.sdk.caseEvent

import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonPropertyOrder
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonValue
import tools.jackson.databind.JsonNode
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.run.RunOrigin
import io.whozoss.agentos.sdk.tool.EnrichmentPhaseTrace
import io.whozoss.agentos.sdk.usage.LlmUsage
import java.time.Instant
import java.util.UUID

/**
 * Type identifier for case events.
 * Values match the simple class names of each CaseEvent subtype,
 * used as the Jackson discriminant for polymorphic (de)serialization.
 */
enum class CaseEventType(
    @JsonValue val value: String,
) {
    STATUS("CaseStatusEvent"),
    AGENT_SELECTED("AgentSelectedEvent"),
    MESSAGE("MessageEvent"),
    TOOL_REQUEST("ToolRequestEvent"),
    TOOL_RESPONSE("ToolResponseEvent"),
    THINKING("ThinkingEvent"),
    AGENT_FINISHED("AgentFinishedEvent"),
    AGENT_RUNNING("AgentRunningEvent"),
    WARN("WarnEvent"),
    ERROR("ErrorEvent"),
    QUESTION("QuestionEvent"),
    ANSWER("AnswerEvent"),
    INTENTION_GENERATED("IntentionGeneratedEvent"),
    TOOL_SELECTED("ToolSelectedEvent"),
    TEXT_CHUNK("TextChunkEvent"),
    PENDING_CONFIRMATION("PendingConfirmationEvent"),
    CONFIRMATION_RESOLVED("ConfirmationResolvedEvent"),
    CASE_UPDATED("CaseUpdatedEvent"),
    SUB_CASE_STARTED("SubCaseStartedEvent"),
    SUB_CASE_FINISHED("SubCaseFinishedEvent"),
    MESSAGE_DELETED("MessageDeletedEvent"),
    ;

    fun isFirstLevel(): Boolean = this in listOf(MESSAGE, QUESTION, ANSWER)

    companion object {
        @JvmStatic
        @JsonCreator
        fun fromValue(value: String): CaseEventType =
            entries.firstOrNull { it.value == value }
                ?: throw IllegalArgumentException("Unknown CaseEventType value: $value")
    }
}

/**
 * Base interface for all case events.
 * Events are emitted during case execution to provide real-time updates.
 *
 * Implements Entity interface for standard CRUD operations.
 *
 * Jackson polymorphism: the `type` field (CaseEventType.value = class name)
 * is used as discriminant for serialization and deserialization.
 */
@JsonPropertyOrder(alphabetic = true)
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
@JsonSubTypes(
    JsonSubTypes.Type(value = CaseStatusEvent::class, name = "CaseStatusEvent"),
    JsonSubTypes.Type(value = AgentSelectedEvent::class, name = "AgentSelectedEvent"),
    JsonSubTypes.Type(value = MessageEvent::class, name = "MessageEvent"),
    JsonSubTypes.Type(value = ToolRequestEvent::class, name = "ToolRequestEvent"),
    JsonSubTypes.Type(value = ToolResponseEvent::class, name = "ToolResponseEvent"),
    JsonSubTypes.Type(value = ThinkingEvent::class, name = "ThinkingEvent"),
    JsonSubTypes.Type(value = AgentFinishedEvent::class, name = "AgentFinishedEvent"),
    JsonSubTypes.Type(value = AgentRunningEvent::class, name = "AgentRunningEvent"),
    JsonSubTypes.Type(value = WarnEvent::class, name = "WarnEvent"),
    JsonSubTypes.Type(value = ErrorEvent::class, name = "ErrorEvent"),
    JsonSubTypes.Type(value = QuestionEvent::class, name = "QuestionEvent"),
    JsonSubTypes.Type(value = AnswerEvent::class, name = "AnswerEvent"),
    JsonSubTypes.Type(value = IntentionGeneratedEvent::class, name = "IntentionGeneratedEvent"),
    JsonSubTypes.Type(value = ToolSelectedEvent::class, name = "ToolSelectedEvent"),
    JsonSubTypes.Type(value = TextChunkEvent::class, name = "TextChunkEvent"),
    JsonSubTypes.Type(value = PendingConfirmationEvent::class, name = "PendingConfirmationEvent"),
    JsonSubTypes.Type(value = ConfirmationResolvedEvent::class, name = "ConfirmationResolvedEvent"),
    JsonSubTypes.Type(value = CaseUpdatedEvent::class, name = "CaseUpdatedEvent"),
    JsonSubTypes.Type(value = SubCaseStartedEvent::class, name = "SubCaseStartedEvent"),
    JsonSubTypes.Type(value = SubCaseFinishedEvent::class, name = "SubCaseFinishedEvent"),
    JsonSubTypes.Type(value = MessageDeletedEvent::class, name = "MessageDeletedEvent"),
)
sealed interface CaseEvent : Entity {
    val namespaceId: UUID
    val caseId: UUID
    val timestamp: Instant
    val type: CaseEventType
}

/**
 * Marker interface for [CaseEvent] subtypes that must NOT be persisted.
 *
 * Transient events are emitted on the SSE flow for real-time display but carry
 * no replay value — they are superseded by the durable events that follow them
 * (e.g. [TextChunkEvent]s are superseded by the final [MessageEvent]).
 *
 * Rules for transient events:
 * - They reach the SSE flow unconditionally.
 * - They are never written to the event store (neither in-memory nor Neo4j).
 * - They are never pushed into the runtime's in-memory event list.
 *
 * Plugin authors may mark their own event subtypes as transient by implementing
 * this interface alongside [CaseEvent].
 */
interface TransientCaseEvent

/**
 * Emitted when the case status changes.
 */
data class CaseStatusEvent(
    override val metadata: EntityMetadata,
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val status: CaseStatus,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.STATUS
}

data class WarnEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val message: String,
    /** The user the run that emitted this event acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]); null when none. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.WARN
}

data class ErrorEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val message: String,
    /** Machine code of the failure, one of [ErrorEventCodes]; null for a free-text error. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val errorCode: String? = null,
    /** HTTP status returned by the provider when known. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val httpStatus: Int? = null,
    /** The user the run that emitted this event acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]); null when none. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.ERROR
}

/** Stable string values of [ErrorEvent.errorCode], extensible without breaking consumers. */
object ErrorEventCodes {
    const val CONTEXT_TOO_LARGE = "CONTEXT_TOO_LARGE"
    const val PROVIDER_CLIENT_ERROR = "PROVIDER_CLIENT_ERROR"
    const val PROVIDER_SERVER_ERROR = "PROVIDER_SERVER_ERROR"
}

/**
 * Emitted when an agent is selected to process the case.
 */
data class AgentSelectedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val agentId: UUID,
    val agentName: String,
    /** Non-null only when this selection resumes a specific answered question. */
    val questionId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.AGENT_SELECTED
}

data class AgentFinishedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val agentId: UUID,
    val agentName: String,
    val llmProvider: String? = null,
    val llmModel: String? = null,
    /** Aggregated token usage for this agent run. Null when tracking is not configured. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val llmUsage: LlmUsage? = null,
    /**
     * The iteration limit (`agentos.limits.agent-max-iterations`) this run reached before it
     * finished on its own. Its last message then summarizes the work done so far, and a new
     * message lets it continue. Null when the run ended before the limit.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val maxIterationsReached: Int? = null,
    /** Tokens in the context of the last LLM call of this run (prompt incl. cache + its output). Null when not tracked. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val contextTokens: Long? = null,
    /** Context window (tokens) of the model this run used, from AiModel.contextWindow. Null when not configured. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val contextWindow: Long? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.AGENT_FINISHED
}

data class AgentRunningEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val agentId: UUID,
    val agentName: String,
    val llmProvider: String? = null,
    val llmModel: String? = null,
    /**
     * The user the run acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal.userId]). Persisted with the run so that
     * a restart gives the same run the same identity; null on events recorded before it existed.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
    /**
     * The event that started the turn this run belongs to (see [io.whozoss.agentos.sdk.run.RunPrincipal.triggeredByEventId]).
     * Null on events recorded before it existed.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val triggeredByEventId: UUID? = null,
    /** Why the run started (see [io.whozoss.agentos.sdk.run.RunPrincipal.origin]); null on events recorded before it existed. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val runOrigin: RunOrigin? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.AGENT_RUNNING
}

/**
 * Emitted when a message is added to the context.
 *
 * [sessionContext] carries optional opaque application-level context at the time the user
 * sent the message (e.g. current page type, entity type/id, edit mode). It is persisted
 * for traceability but never replayed as a conversational message — only the most recent
 * user [MessageEvent] that carries a non-null [sessionContext] has it injected into the
 * LLM prompt (as a synthetic context block prepended to the message).
 */
data class MessageEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val actor: Actor,
    val content: List<MessageContent>,
    /** Opaque application context at send time. Null when no context was provided. */
    val sessionContext: Map<String, Any?>? = null,
    /** Durable execution attribution for agent-authored messages; null for user messages. */
    val llmProvider: String? = null,
    /** Durable execution attribution for agent-authored messages; null for user messages. */
    val llmModel: String? = null,
    /**
     * Reasoning effort the provider received for this message, after the provider's own limits (vLLM
     * and Ollama stop at HIGH); null for user messages and when no effort was sent.
     */
    val reasoningEffort: ReasoningEffort? = null,
    /**
     * Reasoning effort asked for this message (the case's, else the model's), before the provider's
     * limits; null for user messages and when none was asked. When it is set and [reasoningEffort] is
     * null, the level was not applied: the provider takes no effort (Anthropic, Gemini).
     */
    val requestedReasoningEffort: ReasoningEffort? = null,
    /** False for passive human discussion; legacy messages start an agent turn. */
    val startsAgentTurn: Boolean = true,
    /**
     * Id of the user [MessageEvent] this message re-runs, null for a regular message.
     *
     * The history of a case is an append-only log: nothing is ever removed or edited. A USER message
     * with `rerunOf = X` says that the conversation restarts from just before X and that this message
     * takes its place: X and everything recorded after it, up to this message, is no longer part of the
     * effective conversation (see `effectiveConversation` in the service). The full log stays readable.
     */
    val rerunOf: UUID? = null,
    /**
     * For a message written by an agent: the user the run acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]).
     * Null for a user message, whose author is [actor], and on events recorded before it existed.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.MESSAGE
}

/**
 * Emitted when a tool is requested.
 *
 * [enrichmentPhases] carries the per-phase trace produced by
 * [AgentAdvanced.runEnrichmentPhases] when the tool declares intermediate enrichment
 * phases. Null when the tool has no enrichment phases (the common case), so that
 * existing [ToolRequestEvent] construction sites that do not pass this parameter
 * continue to work without change.
 *
 * [roundId], [roundText], [providerCallId] and [agentId] record which model response requested the call, so that a
 * later turn replays the conversation exactly as the model saw it, and the provider finds the prefix it cached. They
 * are null on events recorded before they existed, and for runtimes that do not record them: those calls are
 * replayed as before.
 */
data class ToolRequestEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val toolRequestId: String,
    val toolName: String,
    val args: String?,
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val enrichmentPhases: List<EnrichmentPhaseTrace>? = null,
    /** Identifies the model response that requested this call: the calls sharing it were requested together. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val roundId: String? = null,
    /** The text of that response, before its tool calls. Set on the first call of the response only, when not empty. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val roundText: String? = null,
    /** The id the model gave this call, which differs from [toolRequestId]. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val providerCallId: String? = null,
    /** The agent whose model requested the call: [roundText] is that agent's own words, not another agent's. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val agentId: UUID? = null,
    /** The user the run that requested the call acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]); null on older events. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.TOOL_REQUEST
}

/**
 * Emitted when a tool execution completes.
 *
 * [metadata] carries opaque integration-specific data returned by the tool alongside its
 * textual [output]. Downstream tool calls in the same case can read it back via
 * [io.whozoss.agentos.sdk.tool.ToolContext.caseEvents] to perform coherence checks
 * (e.g. verifying that a referenced entity was fetched before being mutated).
 * The map is empty when the tool returned no metadata.
 *
 * [images] carries the visual attachments produced by the tool (see
 * [io.whozoss.agentos.sdk.tool.ToolExecutionResult.images]). [output] stays the textual
 * summary of the execution; provider tool responses are text-only, so images are delivered
 * to the LLM separately at prompt-build time.
 *
 * [structuredOutput] carries the machine-readable result when the tool declares an
 * [io.whozoss.agentos.sdk.tool.StandardTool.outputSchema]. Null for text-only tools.
 */
data class ToolResponseEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val toolRequestId: String,
    val toolName: String,
    val output: MessageContent,
    val success: Boolean = true,
    /** Wall-clock duration of the tool execution in milliseconds, null when not measured. */
    val durationMs: Long? = null,
    /** Opaque metadata returned by the tool. Empty map when the tool produced no metadata. */
    val toolMetadata: Map<String, Any?> = emptyMap(),
    /** Images produced by the tool. Empty list when the tool produced no image. */
    val images: List<MessageContent.Image> = emptyList(),
    /** Structured output conforming to [io.whozoss.agentos.sdk.tool.StandardTool.outputSchema], null for text-only tools. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val structuredOutput: JsonNode? = null,
    /** The user the tool ran for (see [io.whozoss.agentos.sdk.run.RunPrincipal]); null on older events. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.TOOL_RESPONSE
}

/**
 * Emitted to indicate the case is thinking/processing.
 * Transient: streamed live but not persisted.
 */
data class ThinkingEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
) : CaseEvent,
    TransientCaseEvent {
    override val type: CaseEventType = CaseEventType.THINKING
}

/**
 * Emitted when an agent asks a question to the user via a tool.
 * The user can respond asynchronously via an AnswerEvent.
 *
 * @param userId When non-null, identifies the specific user this question is directed at.
 *   Null means the question is addressed to any user of the case.
 * @param questionType Controls how the UI should render the response input.
 *   [QuestionType.OPEN_CHOICE] requires [options] to be non-null and non-empty.
 */
data class QuestionEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val agentId: UUID,
    val agentName: String,
    val question: String,
    val options: List<String>? = null,
    val questionType: QuestionType = QuestionType.FREE_TEXT,
    /** Identifies the specific user this question is directed at. Null = any user. */
    val userId: UUID? = null,
    /** The user the run that asked acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]); null on older events. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.QUESTION

    /**
     * Create an AnswerEvent that references this question.
     */
    fun createAnswer(
        actor: Actor,
        answer: String,
    ): AnswerEvent =
        AnswerEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            questionId = id,
            actor = actor,
            answer = answer,
        )
}

/**
 * Emitted when a user responds to a QuestionEvent.
 * References the original question via questionId.
 */
data class AnswerEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val questionId: UUID,
    val actor: Actor,
    val answer: String,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.ANSWER
}

/**
 * Emitted when an agent generates an intention for the next step and selects the tool to call.
 * Replaces the separate ToolSelectedEvent in the advanced execution flow — both are produced
 * by a single LLM call so they are always consistent.
 * Used for observability and potential resumption of interrupted runs.
 */
data class IntentionGeneratedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val agentId: UUID,
    val intention: String,
    /** Name of the tool selected by the LLM in the same call that produced [intention]. */
    val toolName: String,
    /**
     * When `true`, this event was produced by the fallback path of [AgentIntentionGenerator]
     * after all retry attempts were exhausted. The [intention] describes the failure reason
     * and the [toolName] is always [AgentIntentionGenerator.ANSWER_TOOL].
     * [AgentAdvanced.generateFinalResponse] uses this flag to instruct the LLM to inform
     * the user that the requested action was NOT performed.
     */
    val isFailedIntention: Boolean = false,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.INTENTION_GENERATED
}

/**
 * Emitted when an agent selects a tool to execute.
 * Used for observability and debugging.
 */
data class ToolSelectedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val agentId: UUID,
    val toolName: String,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.TOOL_SELECTED
}

/**
 * Emitted during streaming text generation.
 * Allows progressive display of agent responses.
 * Transient: streamed live but not persisted.
 */
data class TextChunkEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val chunk: String,
) : CaseEvent,
    TransientCaseEvent {
    override val type: CaseEventType = CaseEventType.TEXT_CHUNK
}

/**
 * Emitted when a tool execution was deferred awaiting explicit user confirmation.
 *
 * The pairing with [ConfirmationResolvedEvent] (matched on
 * [ConfirmationResolvedEvent.pendingEventId]) is what `AgentAdvanced` uses to detect
 * unresolved confirmations on case re-entry — including after a server restart.
 *
 * @param toolRequestId The id of the [ToolRequestEvent] that triggered this pending
 *   (kept for traceability with the LLM-visible tool-call cycle).
 * @param toolName The qualified tool name (e.g. `FILES__remove`).
 * @param inputJson The tool input, serialized as JSON. Stored as a String to stay
 *   classloader-safe across plugin/service boundaries (no `Class.forName`). The owning
 *   tool receives it as-is via `StandardTool.executeWithJson(argsJson, ctx)` and
 *   parses on its own terms inside the plugin classloader.
 * @param toolConfirmationInstructions Optional tool-supplied instructions appended to the
 *   `ConfirmationManager.analyzeConfirmation` prompt.
 * @param principalUserId The user the run acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]): the only one
 *   who may answer unless the confirmation delegation of the namespace or case says otherwise. Null on events
 *   recorded before it existed, where the owner of the run is read from the history instead.
 * @param personalCredential Whether the tool runs with the principal's own (user-scoped) auth setting. Such a tool
 *   is delegable only when the delegation names it exactly. Defaults to false on older events.
 * @param actingUserId Same as [principalUserId], kept for symmetry with the other events a run emits.
 */
data class PendingConfirmationEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val toolRequestId: String,
    val toolName: String,
    val inputJson: String,
    val toolConfirmationInstructions: String = "",
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val principalUserId: UUID? = null,
    val personalCredential: Boolean = false,
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.PENDING_CONFIRMATION
}

/**
 * Marker that closes a [PendingConfirmationEvent].
 *
 * Carries the resolution outcome and a back-reference to the pending event id, so the
 * orchestrator can detect "all confirmations for this case are resolved" without
 * scanning tool-call ids.
 *
 * Note (WZ-31596 F4): the [ToolResponseEvent] emitted post-resolution and paired on
 * the originating [PendingConfirmationEvent.toolRequestId] is a synthetic re-emission.
 * The original [ToolRequestEvent] never produced a native tool response at its turn;
 * this synthetic response exists solely to feed `lastToolResponse` for
 * `AgentIntentionGenerator` on the next intention turn. Audit / replay consumers that
 * pair `ToolRequestEvent ↔ ToolResponseEvent` via `toolRequestId` will see an
 * artificially coherent pair — the actual side-effect happened during confirmation
 * resolution, not at the original tool-call turn.
 */
data class ConfirmationResolvedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val pendingEventId: UUID,
    val confirmed: Boolean,
    /**
     * WZ-31596: textual result of [StandardTool.executeWithJson] (when confirmed) or
     * [StandardTool.onRejected] (when rejected). Stored on the marker so that
     * `convertEventsToMessages` can inject a synthetic tool_result for the LLM without
     * having to re-execute the tool.
     */
    val resultText: String = "",
    /**
     * The user who gave the answer that resolved the confirmation: the principal, or a case administrator when the
     * delegation allowed it. Null on events recorded before it existed and when the confirmation was closed by the
     * system.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val answeredBy: UUID? = null,
    /** The user the run acts for (see [io.whozoss.agentos.sdk.run.RunPrincipal]); the tool ran with their credentials. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    val actingUserId: UUID? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.CONFIRMATION_RESOLVED
}

/** Outcome of a completed sub-case delegation. */
enum class SubCaseOutcome {
    SUCCESS,
    WAITING_USER,
    ERROR,
    TIMEOUT,
    KILLED,
}

/** Durable parent-case observation emitted after a delegated sub-case starts or resumes. */
data class SubCaseStartedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val delegationId: UUID,
    val toolRequestId: String,
    val subCaseId: UUID,
    val agentName: String,
    val task: String,
    val resumed: Boolean,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.SUB_CASE_STARTED
}

/** Durable parent-case observation emitted exactly once for each started delegation. */
data class SubCaseFinishedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val delegationId: UUID,
    val toolRequestId: String,
    val subCaseId: UUID,
    val agentName: String,
    val outcome: SubCaseOutcome,
    val errorType: String? = null,
) : CaseEvent {
    override val type: CaseEventType = CaseEventType.SUB_CASE_FINISHED
}

/**
 * Emitted when a [io.whozoss.agentos.sdk.caseFlow.Case] is updated outside of the normal
 * agent execution flow (e.g. automatic title generation).
 *
 * Transient: streamed to SSE clients for real-time UI refresh but never persisted —
 * the durable state is already written directly on the Case entity before this event
 * is emitted.
 *
 * @param title New case title when it was updated, null when unchanged.
 */
data class CaseUpdatedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val title: String? = null,
) : CaseEvent,
    TransientCaseEvent {
    override val type: CaseEventType = CaseEventType.CASE_UPDATED
}

/**
 * Emitted when messages were hard-deleted from the case: clients drop these events from their timeline.
 *
 * Transient: the events are already physically removed from the store when it is emitted, and it is never replayed
 * (a client that reconnects simply no longer receives the deleted events).
 *
 * @param messageId The message the user deleted.
 * @param deletedEventIds Every event removed with it: the message itself, plus the events a deleted re-run had cut
 *   out of the conversation, which would otherwise come back into it.
 */
data class MessageDeletedEvent(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val namespaceId: UUID,
    override val caseId: UUID,
    override val timestamp: Instant = Instant.now(),
    val messageId: UUID,
    val deletedEventIds: List<UUID>,
) : CaseEvent,
    TransientCaseEvent {
    override val type: CaseEventType = CaseEventType.MESSAGE_DELETED
}
