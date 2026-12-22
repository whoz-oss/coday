package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.sdk.tool.StandardTool

/**
 * One behaviour of the agent loop.
 *
 * The [AgentPipeline] tries the steps in order on every pass. The first step whose [apply] does
 * something wins the pass, and the pipeline starts again from the first step on the new state.
 * A step that has nothing to do returns [StepResult.NotApplicable] and the next one gets its
 * chance. Adding a behaviour means adding a step, not a branch in a loop.
 *
 * Besides [apply], a step can contribute to the two other moments of a turn, so a feature keeps
 * all its pieces in one place:
 * - [beforeIntention]: just before the intention LLM call (add a hint, or stop the turn).
 * - [onTurnEnd]: once the turn ends normally, before [io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent].
 */
internal interface AgentStep {
    val name: String

    /** The tools this step offers to the LLM (presented in the intention and final prompts). */
    val tools: List<StandardTool<*>> get() = emptyList()

    suspend fun apply(run: AgentRun): StepResult = StepResult.NotApplicable

    suspend fun beforeIntention(run: AgentRun): IntentionCheck = IntentionCheck.Proceed()

    suspend fun onTurnEnd(run: AgentRun) {}
}

internal sealed interface StepResult {
    /** Nothing to do for this step: the pipeline tries the next one. */
    data object NotApplicable : StepResult

    /** The step changed the state: the pipeline starts a new pass from the first step. */
    data object StateChanged : StepResult

    /** The turn is over: run every [AgentStep.onTurnEnd], then finish. */
    data object EndTurn : StepResult

    /** The agent waits for the user (confirmation question asked or still unanswered): finish now. */
    data object AwaitUser : StepResult
}

internal sealed interface IntentionCheck {
    data class Proceed(
        val hint: String? = null,
    ) : IntentionCheck

    /** Skip the LLM call: [warning] is recorded, [intention] becomes the answer intention of the turn. */
    data class Stop(
        val warning: String,
        val intention: String,
    ) : IntentionCheck
}
