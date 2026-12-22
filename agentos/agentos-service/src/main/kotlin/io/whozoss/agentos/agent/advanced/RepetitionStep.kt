package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentIntentionGenerator
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import mu.KLogging

/**
 * Guards against the LLM calling the same tool with the same arguments over and over.
 *
 * It only acts [beforeIntention]: the first time a repetition is detected, the LLM gets a
 * warning in its next intention prompt; if the repetition persists, the turn is stopped.
 */
internal class RepetitionStep(
    private val agentName: String,
) : AgentStep {
    override val name = "repetition"

    override suspend fun beforeIntention(run: AgentRun): IntentionCheck =
        when (val outcome = evaluate(detect(run.history))) {
            null -> IntentionCheck.Proceed()
            is RepetitionOutcome.Warned -> IntentionCheck.Proceed(hint = outcome.message)
            is RepetitionOutcome.ForceStop ->
                IntentionCheck.Stop(
                    warning = outcome.message,
                    intention = "Previous tool execution was stopped due to too many repetitions, the operation is not completed.",
                )
        }

    /**
     * Counts the maximum repetition of any (toolName, args) pair within the last
     * [REPETITION_WINDOW] tool responses **of the current turn**.
     *
     * "Current turn" means events strictly after the last user [MessageEvent] in the
     * history. This prevents tool calls from previous conversation turns from being
     * mistaken for an ongoing loop when the agent is reloaded with full case history.
     *
     * Returns `null` when the current-turn window is not yet full or when it contains
     * a synthetic [ToolResponseEvent] from a confirmation resolution (user-validated,
     * not a loop). No threshold comparison is done here — that is [evaluate]'s job.
     */
    fun detect(events: List<CaseEvent>): ToolRepetition? {
        val lastUserMessageIndex = events.indexOfLast { it is MessageEvent && it.actor.role == ActorRole.USER }
        val currentTurnEvents = if (lastUserMessageIndex >= 0) events.drop(lastUserMessageIndex + 1) else events

        val resolvedPendingIds =
            currentTurnEvents
                .filterIsInstance<ConfirmationResolvedEvent>()
                .mapTo(mutableSetOf()) { it.pendingEventId }
        val syntheticToolRequestIds =
            currentTurnEvents
                .filterIsInstance<PendingConfirmationEvent>()
                .filter { it.metadata.id in resolvedPendingIds }
                .mapTo(mutableSetOf()) { it.toolRequestId }

        val argsByRequestId =
            currentTurnEvents
                .filterIsInstance<ToolRequestEvent>()
                .associate { it.toolRequestId to (it.args?.trim() ?: "") }

        val window =
            currentTurnEvents
                .filterIsInstance<ToolResponseEvent>()
                .takeLast(REPETITION_WINDOW)

        if (window.size < REPETITION_WINDOW || window.any { it.toolRequestId in syntheticToolRequestIds }) return null

        return window
            .groupingBy { e -> e.toolName to (argsByRequestId[e.toolRequestId] ?: "") }
            .eachCount()
            .entries
            .filter { it.value >= REPETITION_THRESHOLD }
            .maxByOrNull { it.value }
            ?.let { (key, count) -> ToolRepetition(toolName = key.first, count = count) }
    }

    /**
     * Applies the repetition policy: [RepetitionOutcome.Warned] when the threshold is just
     * reached, [RepetitionOutcome.ForceStop] when it is exceeded (the warning was ignored).
     */
    fun evaluate(repetition: ToolRepetition?): RepetitionOutcome? =
        when {
            repetition == null -> {
                null
            }

            repetition.count < REPETITION_THRESHOLD -> {
                null
            }

            repetition.count > REPETITION_THRESHOLD -> {
                logger.warn {
                    "[$agentName] Repetition loop persists after warning for tool '${repetition.toolName}' — forcing stop"
                }
                RepetitionOutcome.ForceStop(
                    "Agent is stuck in a repetition loop on tool '${repetition.toolName}' " +
                        "(${repetition.count} calls) and did not stop after warning. " +
                        "Forcing loop termination.",
                )
            }

            else -> {
                logger.warn {
                    "Repetition loop detected: ${repetition.toolName} called ${repetition.count} times " +
                        "within the last $REPETITION_WINDOW tool calls"
                }
                RepetitionOutcome.Warned(
                    "Calling a tool with the same parameters will produce the same results.\n" +
                        "You have called the tool ${repetition.toolName} ${repetition.count} times " +
                        "within the last $REPETITION_WINDOW tool calls. " +
                        "If the tool has not added meaningful information to the conversation, " +
                        "stop calling it and consider the next step toward achieving the user's goal. " +
                        "If you do not have enough information to proceed, use ${AgentIntentionGenerator.ANSWER_TOOL} " +
                        "to ask the user for further instructions.",
                )
            }
        }

    companion object : KLogging() {
        /** How many recent tool responses to inspect for repetition. */
        const val REPETITION_WINDOW = 5

        /** How many identical (toolName, args) calls within the window trigger a warning. */
        const val REPETITION_THRESHOLD = 3
    }
}
