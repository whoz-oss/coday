package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.sdk.caseEvent.WarnEvent

/** Ends the turn as soon as the run is asked to stop (interrupt, kill, cost limit). */
internal object StopRequestedStep : AgentStep {
    override val name = "stop-requested"

    override suspend fun apply(run: AgentRun): StepResult = if (run.shouldContinue()) StepResult.NotApplicable else StepResult.EndTurn
}

/** Ends the turn when the LLM chose to answer the user instead of calling a tool. */
internal object AnswerStep : AgentStep {
    override val name = "answer"

    override suspend fun apply(run: AgentRun): StepResult = if (run.lastIntentionIsAnswer()) StepResult.EndTurn else StepResult.NotApplicable
}

/**
 * Caps the number of intentions in a turn. Placed last among the steps, so it only blocks a new
 * intention: the work of the current one (parameters, execution) always completes first.
 */
internal class IterationBudgetStep(
    private val maxIterations: Int,
) : AgentStep {
    override val name = "iteration-budget"

    override suspend fun apply(run: AgentRun): StepResult =
        if (run.iterations >= maxIterations) StepResult.EndTurn else StepResult.NotApplicable

    override suspend fun onTurnEnd(run: AgentRun) {
        if (run.iterations >= maxIterations) {
            run.emit(
                WarnEvent(
                    namespaceId = run.namespaceId,
                    caseId = run.caseId,
                    message = "Agent reached maximum iterations ($maxIterations) without completing",
                ),
            )
        }
    }
}
