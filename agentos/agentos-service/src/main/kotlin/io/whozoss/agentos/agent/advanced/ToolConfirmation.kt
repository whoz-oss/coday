package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentAdvancedContext
import io.whozoss.agentos.agent.ConfirmationDecision
import io.whozoss.agentos.agent.ConfirmationResolution
import io.whozoss.agentos.metrics.ToolMetricsService
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import mu.KLogging

/**
 * The user's consent around a tool call, used by every [ToolStep] for its own tool.
 *
 * Before the call ([gate]), when [StandardTool.getConfirmationMode] is not [ConfirmationMode.NONE]:
 * - [ConfirmationMode.INFER] with implicit consent in the conversation: the tool runs right away.
 * - otherwise: a [PendingConfirmationEvent] and a question are emitted, and the agent waits for
 *   the user.
 *
 * On the next run ([resolve]), only the user's messages after the question count as an answer;
 * an LLM judge reads them:
 * - confirmed: the tool runs; refused: [StandardTool.onRejected]. Either way the resolution is
 *   recorded and the turn continues, so the LLM can comment on the outcome.
 * - ambiguous: a clarification question is asked and the agent keeps waiting.
 * - no answer yet, run stopped, or tool failed: the agent stops for this run.
 */
internal class ToolConfirmation(
    private val agentName: String,
    private val context: AgentAdvancedContext,
    private val toolInvoker: ToolInvoker,
    private val guidelines: UserFacingGuidelines,
    private val toolMetricsService: ToolMetricsService?,
) {
    /**
     * Stops [request] for the user's consent when [tool] needs it. [StepResult.NotApplicable]
     * when it does not: the caller runs the tool itself.
     */
    suspend fun gate(
        run: AgentRun,
        tool: StandardTool<*>,
        request: ToolRequestEvent,
    ): StepResult {
        val toolContext = toolInvoker.contextFor(tool.name, run.namespaceId, request.toolRequestId)
        val mode = tool.getConfirmationMode(request.args, toolContext)
        if (mode == ConfirmationMode.NONE) return StepResult.NotApplicable

        return if (needsExplicitConfirmation(run, tool, mode, request.args)) {
            askForConfirmation(run, tool, request)
        } else {
            executeUnderImplicitConsent(run, tool, request, toolContext)
        }
    }

    /** Settles [pending], the question a previous run asked about [tool]. */
    suspend fun resolve(
        run: AgentRun,
        tool: StandardTool<*>,
        pending: PendingConfirmationEvent,
    ): StepResult =
        when (settle(run, tool, pending)) {
            ConfirmationResolution.Applied, ConfirmationResolution.Rejected -> StepResult.StateChanged
            ConfirmationResolution.Unresolved, ConfirmationResolution.Aborted -> StepResult.AwaitUser
        }

    private suspend fun settle(
        run: AgentRun,
        tool: StandardTool<*>,
        pending: PendingConfirmationEvent,
    ): ConfirmationResolution {

        // Only events strictly AFTER the pending count as a reply (index comparison, not timestamps).
        val events = run.history.toList()
        val pendingIndex = events.indexOfFirst { it.metadata.id == pending.metadata.id }
        val eventsAfterPending = if (pendingIndex >= 0) events.subList(pendingIndex + 1, events.size) else emptyList()
        val reply =
            eventsAfterPending
                .filterIsInstance<MessageEvent>()
                .lastOrNull { it.actor.role == ActorRole.USER }
                ?.content
                ?.filterIsInstance<MessageContent.Text>()
                ?.joinToString(" ") { it.content }
        if (reply.isNullOrBlank()) return ConfirmationResolution.Unresolved

        // The judge only sees the history from the question on, so an earlier "yes" cannot count.
        val eventsFromPending = events.subList(pendingIndex, events.size)
        val decision =
            context.confirmationManager.analyzeConfirmation(
                chatClient = context.chatClient,
                firstLevelHistory = context.buildMessages(eventsFromPending.filter { it.type.isFirstLevel() }),
                pendingPayload = pending.inputJson,
                toolInstructions = pending.toolConfirmationInstructions,
            )
        return when {
            decision == ConfirmationDecision.AMBIGUOUS -> {
                val question =
                    context.confirmationManager.formulateQuestion(
                        context = context,
                        chatClient = context.chatClient,
                        accumulatedEvents = eventsFromPending,
                        fallbackLabel = pending.toolName,
                        pendingData = pending.inputJson,
                        guidelines = guidelines.buildUserFacingGuidelines(events),
                    )
                run.record(run.agentMessage(question))
                ConfirmationResolution.Unresolved
            }

            // Guard before a destructive call: the run may have been stopped meanwhile.
            !run.shouldContinue() -> {
                ConfirmationResolution.Unresolved
            }

            else -> {
                applyDecision(run, tool, pending, confirmed = decision == ConfirmationDecision.CONFIRMED)
            }
        }
    }

    private suspend fun applyDecision(
        run: AgentRun,
        tool: StandardTool<*>,
        pending: PendingConfirmationEvent,
        confirmed: Boolean,
    ): ConfirmationResolution {
        var toolResult: ToolExecutionResult? = null
        var executionFailed = false
        val resultText =
            if (!confirmed) {
                tool.onRejected()
            } else {
                val toolContext = toolInvoker.contextFor(pending.toolName, run.namespaceId, pending.toolRequestId)
                when (val invocation = toolInvoker.invoke(tool, pending.inputJson, toolContext)) {
                    is ToolInvocation.Completed -> {
                        toolResult = invocation.result
                        invocation.result.output
                    }

                    is ToolInvocation.Failed -> {
                        executionFailed = true
                        "Error during tool execution: ${invocation.error.message}"
                    }

                    is ToolInvocation.Interrupted -> {
                        executionFailed = true
                        "Error during tool execution: ${invocation.interrupt.message}"
                    }
                }
            }

        // The action took effect only if the user confirmed, the tool did not throw, and it reported success.
        val effectiveSuccess = confirmed && !executionFailed && (toolResult?.success ?: false)
        run.record(
            ConfirmationResolvedEvent(
                namespaceId = run.namespaceId,
                caseId = run.caseId,
                pendingEventId = pending.metadata.id,
                confirmed = effectiveSuccess,
                resultText = resultText,
            ),
        )
        // IN-CHANNEL: the decision prefix tells the LLM how the confirmation ended.
        run.record(run.agentMessage((if (effectiveSuccess) "User confirmed. " else "User declined. ") + resultText))
        // Pairs the original request with a response, so the next intention sees a coherent last tool result.
        run.record(
            run.toolResponse(
                pending.toolRequestId,
                pending.toolName,
                resultText,
                success = effectiveSuccess,
                toolMetadata = toolResult?.metadata ?: emptyMap(),
            ),
        )

        val resolution =
            when {
                confirmed && !executionFailed -> ConfirmationResolution.Applied
                !confirmed -> ConfirmationResolution.Rejected
                else -> ConfirmationResolution.Aborted
            }
        toolMetricsService?.recordConfirmation(
            toolName = pending.toolName,
            agentName = agentName,
            namespaceId = run.namespaceId,
            outcome = resolution.stringRepresentation,
        )
        return resolution
    }

    /** Closes a pending whose tool is gone, so it is not picked up again on every run. */
    suspend fun closeOrphan(
        run: AgentRun,
        pending: PendingConfirmationEvent,
    ): StepResult {
        val reason = "tool '${pending.toolName}' not available in this agent."
        logger.warn { "[AgentAdvanced] closing orphan pending '${pending.toolName}': $reason" }
        val errorText = "Cannot resolve confirmation: $reason"
        run.record(
            ConfirmationResolvedEvent(
                namespaceId = run.namespaceId,
                caseId = run.caseId,
                pendingEventId = pending.metadata.id,
                confirmed = false,
                resultText = errorText,
            ),
        )
        run.record(run.agentMessage(errorText))
        run.record(WarnEvent(namespaceId = run.namespaceId, caseId = run.caseId, message = "Cannot resolve pending confirmation: $reason"))
        return StepResult.AwaitUser
    }

    private fun needsExplicitConfirmation(
        run: AgentRun,
        tool: StandardTool<*>,
        mode: ConfirmationMode,
        argsJson: String?,
    ): Boolean =
        when (mode) {
            ConfirmationMode.EVERY_TIME -> {
                true
            }

            ConfirmationMode.INFER -> {
                context.confirmationManager.shouldConfirm(
                    chatClient = context.chatClient,
                    firstLevelHistory = context.buildMessages(run.history.filter { it.type.isFirstLevel() }),
                    actionLabel = "Tool ${tool.name}",
                    proposedData = argsJson ?: "{}",
                    toolInstructions = tool.getConfirmationInstructions(),
                )
            }

            ConfirmationMode.NONE -> {
                false
            }
        }

    private suspend fun askForConfirmation(
        run: AgentRun,
        tool: StandardTool<*>,
        request: ToolRequestEvent,
    ): StepResult {
        val argsJson = request.args ?: "{}"
        val question =
            context.confirmationManager.formulateQuestion(
                context = context,
                chatClient = context.chatClient,
                accumulatedEvents = run.history,
                fallbackLabel = tool.name,
                pendingData = argsJson,
                guidelines = guidelines.buildUserFacingGuidelines(run.history),
            )
        run.emit(
            PendingConfirmationEvent(
                namespaceId = run.namespaceId,
                caseId = run.caseId,
                toolRequestId = request.toolRequestId,
                toolName = request.toolName,
                inputJson = argsJson,
                toolConfirmationInstructions = tool.getConfirmationInstructions(),
            ),
        )
        // IN-CHANNEL: the question is a regular agent message, so the user answers in free form
        // and the LLM sees the pause in the conversation.
        run.emit(run.agentMessage(question))
        return StepResult.AwaitUser
    }

    /** Implicit consent: an interruption or a failure both become an error response, the turn goes on. */
    private suspend fun executeUnderImplicitConsent(
        run: AgentRun,
        tool: StandardTool<*>,
        request: ToolRequestEvent,
        toolContext: ToolContext,
    ): StepResult {
        fun failure(
            message: String?,
            durationMs: Long?,
        ) = run.toolResponse(request.toolRequestId, request.toolName, "Error executing tool: $message", false, durationMs)

        val response =
            when (val invocation = toolInvoker.invoke(tool, request.args, toolContext)) {
                is ToolInvocation.Completed -> run.toolResponse(request, invocation)
                is ToolInvocation.Failed -> failure(invocation.error.message, invocation.durationMs)
                is ToolInvocation.Interrupted -> failure(invocation.interrupt.message, durationMs = null)
            }
        run.record(response)
        return StepResult.StateChanged
    }

    companion object : KLogging() {
        /** The confirmation question still open when the run starts; none once the turn has begun. */
        fun openConfirmation(run: AgentRun): PendingConfirmationEvent? {
            if (run.turnEvents().isNotEmpty()) return null
            val resolvedIds = run.history.filterIsInstance<ConfirmationResolvedEvent>().mapTo(mutableSetOf()) { it.pendingEventId }
            return run.history.filterIsInstance<PendingConfirmationEvent>().lastOrNull { it.metadata.id !in resolvedIds }
        }
    }
}
