package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentAdvancedContext
import io.whozoss.agentos.agent.AgentIntentionGenerator
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.ThinkingEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import mu.KLogging

/**
 * The LLM call that decides what to do next, run by [AgentPipeline] when no step had anything
 * to do. It does not know which steps exist: it only asks them, through [checks], whether to add
 * a hint to the prompt or to stop the turn instead.
 */
internal class IntentionInference(
    private val agentName: String,
    private val context: AgentAdvancedContext,
    private val intentionGenerator: AgentIntentionGenerator,
    private val maxIterations: Int,
) {
    suspend fun infer(
        run: AgentRun,
        checks: suspend (AgentRun) -> IntentionCheck,
    ): StepResult {
        run.iterations++
        run.emit(ThinkingEvent(namespaceId = run.namespaceId, caseId = run.caseId))

        val check = checks(run)
        val warning =
            when (check) {
                is IntentionCheck.Proceed -> check.hint
                is IntentionCheck.Stop -> check.warning
            }
        // Recorded, so a later pass sees the warning and can escalate.
        warning?.let { run.record(WarnEvent(namespaceId = run.namespaceId, caseId = run.caseId, message = it)) }

        if (check is IntentionCheck.Stop) {
            // Emitted only: the forced intention feeds the final response, not the conversation history.
            val forced =
                IntentionGeneratedEvent(
                    namespaceId = run.namespaceId,
                    caseId = run.caseId,
                    agentId = context.agentId,
                    intention = check.intention,
                    toolName = AgentIntentionGenerator.ANSWER_TOOL,
                    isFailedIntention = false,
                )
            run.emit(forced)
            run.lastIntention = forced
            return StepResult.EndTurn
        }

        val intention =
            intentionGenerator.generate(
                agentName = agentName,
                context = context,
                events = run.history,
                namespaceId = run.namespaceId,
                caseId = run.caseId,
                repetitionWarning = warning,
                tools = run.tools,
            )
        run.record(intention)
        run.lastIntention = intention
        logger.debug {
            "[$agentName] iteration ${run.iterations}/$maxIterations\n\nintention='${intention.intention}\n\n'tool='${intention.toolName}\n\n'"
        }
        return StepResult.StateChanged
    }

    companion object : KLogging()
}
