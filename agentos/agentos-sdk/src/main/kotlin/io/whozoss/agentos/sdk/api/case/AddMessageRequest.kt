package io.whozoss.agentos.sdk.api.case

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import java.util.UUID

/**
 * Request body for `POST /api/cases/{caseId}/messages`.
 *
 * Adds a user message to a case. [mode] HUMAN stores passive team discussion;
 * AGENT invokes the exact authorized [agentName]. Null preserves legacy agent behavior.
 * The [content] field is the plain-text
 * message body. [answerToEventId] optionally links this message to a prior
 * [io.whozoss.agentos.sdk.caseEvent.QuestionEvent] so the agent can correlate the
 * user's answer with the question it asked.
 *
 * [sessionContext] carries opaque application-level context at send time
 * (e.g. current page type, entity type/id). It is persisted for traceability but
 * never replayed as a conversational message — only the most recent user message
 * that carries a non-null [sessionContext] has it injected into the LLM prompt.
 *
 * [rerunOf] optionally re-runs a previous user message of the case: the conversation restarts from just
 * before that message and [content] takes its place (the non-text parts of the original are kept). It is
 * exclusive with [answerToEventId]. See [io.whozoss.agentos.sdk.caseEvent.MessageEvent.rerunOf].
 *
 * [annotations] are the comments of the user on passages of earlier messages of the case, sent with this
 * message (see [io.whozoss.agentos.sdk.caseEvent.MessageContent.Annotation]). With annotations, [content] may be
 * blank. They cannot come with [answerToEventId] or [rerunOf]: a re-run keeps the comments of the message it
 * replaces, and may then have a blank [content].
 *
 * [modelName] (an alias or an API model name) and [reasoningEffort] are the choice of the sender for the agent
 * turn this message starts. They are stored on the message and win, field by field, over the case default and
 * over the agent's own settings; absent means no choice. [modelName] is not checked against the known models: a name
 * that no longer resolves is stored as sent and the run falls back to the agent's own model. Only a new
 * message that starts an agent turn carries a choice: it is refused with 400 together with `mode` HUMAN,
 * [answerToEventId] or [rerunOf] (a re-run copies the choice of the message it replaces).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class AddMessageRequest(
    /** Null preserves legacy agent interaction; HUMAN is passive team discussion. */
    val agentName: String? = null,
    val annotations: List<MessageAnnotationRequest>? = null,
    val answerToEventId: UUID? = null,
    val content: String,
    /** Exact deployed agent name, required only in AGENT mode. */
    val mode: CaseMessageMode? = null,
    val modelName: String? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val rerunOf: UUID? = null,
    val sessionContext: Map<String, Any?>? = null,
)

/** A comment on the passage [quote] of the message [eventId] of the case. */
data class MessageAnnotationRequest(
    val comment: String,
    val eventId: UUID,
    val quote: String,
)

enum class CaseMessageMode { HUMAN, AGENT }
