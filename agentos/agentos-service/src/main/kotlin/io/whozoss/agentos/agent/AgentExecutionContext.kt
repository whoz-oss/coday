package io.whozoss.agentos.agent

import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.tool.ToolContext
import java.time.Instant
import java.util.UUID

/**
 * Execution context for an agent run.
 *
 * Carries the identifiers that define *where* and *for whom* an agent is running.
 * Passed at agent instantiation time so the agent is built with full awareness of
 * its execution environment — namespace context injected into system instructions,
 * tool resolution scoped to the namespace and user, etc.
 *
 * @param caseId The case this agent run belongs to, or null when the context is built
 *   outside of a live case (e.g. definition resolution for a debug endpoint).
 * @param caseCreatedAt The case's immutable creation timestamp, used to resolve the date-sharded
 *   case file-exchange root. Null when [caseId] is null.
 * @param caseEventsProvider Returns the live event list of the current case at the moment
 *   of invocation. Evaluated lazily so tool calls during a single agent run see events
 *   produced by prior tool calls in the same turn (e.g. a read before a write).
 *   Ignored when [caseId] is null.
 * @param emitEvent Callback to persist and emit a [CaseEvent] into the live case's SSE stream.
 *   Used by [io.whozoss.agentos.auth.OAuthFlowService] to emit [io.whozoss.agentos.sdk.caseEvent.QuestionEvent]s
 *   during interactive OAuth flows. Returns the persisted event (with stable id).
 *   Null when running outside a live case (e.g. definition resolution for a debug endpoint).
 * @param usageAccumulator When non-null, [io.whozoss.agentos.chat.ChatClientProvider] wraps the model in
 *   [io.whozoss.agentos.chat.UsageTrackingChatModel] to record each provider request.
 *   The caller retrieves the totals at the end of the run and attaches them to [io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent].
 *   Null when usage tracking is not needed (e.g. definition resolution, tests).
 * @param reasoningEffort The case-level override of the reasoning effort ([io.whozoss.agentos.caseFlow.Case.reasoningEffort]),
 *   read at the start of the run. Null means each agent uses the effort of its model. Replaces the effort of
 *   the model whatever it has configured.
 * @param modelName The case-level override of the AI model ([io.whozoss.agentos.caseFlow.Case.modelName], an alias or
 *   an API model name), read at the start of the run. Null means each agent uses its own model. Replaces the model
 *   of the agent; when it no longer resolves, the agent's own model is used instead.
 * @param steeringInbox Where the user of the run can leave messages for the agent while it works (issue #1785).
 *   Created for every run, but only an [AgentSimple] reads it, and only [io.whozoss.agentos.caseFlow.CaseServiceImpl]
 *   makes it reachable, for that agent type. Null outside a live run.
 */
data class AgentExecutionContext(
    val namespaceId: UUID,
    val caseId: UUID? = null,
    val caseCreatedAt: Instant? = null,
    val userId: UUID? = null,
    val caseEventsProvider: () -> List<CaseEvent> = { emptyList() },
    val emitEvent: ((CaseEvent) -> CaseEvent)? = null,
    val usageAccumulator: UsageAccumulator? = null,
    val reasoningEffort: ReasoningEffort? = null,
    val modelName: String? = null,
    val steeringInbox: SteeringInbox? = null,
) {
    fun toToolContext(
        userExternalId: String?,
        agentName: String?,
    ): ToolContext =
        ToolContext(
            namespaceId = namespaceId,
            userId = userId,
            userExternalId = userExternalId,
            caseEvents = caseEventsProvider(),
            agentName = agentName,
            runCaseId = caseId,
        )
}
