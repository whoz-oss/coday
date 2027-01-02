package io.whozoss.agentos.agent

import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.run.RunPrincipal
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
 * @param projectId The project the case belongs to ([io.whozoss.agentos.caseFlow.Case.projectId]), read at the start of
 *   the run. Null for a namespace-level case and outside a live case. It adds the project file scope to the run.
 * @param principal Who the run acts for, fixed when its turn started (see [RunPrincipal]). Null outside a live case.
 *   When set, [userId] is its user: read it for the origin of the run and the event that started it.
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
    val projectId: UUID? = null,
    val principal: RunPrincipal? = null,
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
