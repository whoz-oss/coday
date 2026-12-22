package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.agent.ConfirmationConfigurationException
import io.whozoss.agentos.agent.ToolNotFoundException
import io.whozoss.agentos.agent.emitInterruptAndFinishEvents
import io.whozoss.agentos.agent.emitProviderErrorAndFinishEvents
import io.whozoss.agentos.agent.handleGenericAgentException
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.StandardTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.FlowCollector
import mu.KLogging
import org.springframework.ai.retry.NonTransientAiException

/**
 * Drives a run: on each pass, the first [AgentStep] that applies wins; when none applies, the
 * [IntentionInference] asks the LLM what to do next. Passes repeat until a step ends the turn or
 * makes the agent wait for the user.
 *
 * The driver holds no feature logic: confirmation, repetition, budgets and the final answer all
 * live in steps. It only knows how a turn ends and how errors are reported.
 */
internal class AgentPipeline(
    private val steps: List<AgentStep>,
    private val inference: IntentionInference,
) {
    /** Every tool offered by a step, in step order. */
    val tools: List<StandardTool<*>> = steps.flatMap { it.tools }

    suspend fun FlowCollector<CaseEvent>.drive(run: AgentRun) {
        try {
            while (true) {
                when (pass(run)) {
                    StepResult.NotApplicable, StepResult.StateChanged -> continue
                    StepResult.EndTurn -> steps.forEach { it.onTurnEnd(run) }
                    StepResult.AwaitUser -> Unit
                }
                emit(run.agentFinished())
                return
            }
        } catch (e: AgentInterrupt) {
            // Not an error: a tool requested a structured interruption of this agent run.
            emitInterruptAndFinishEvents(run.agent, e, run.namespaceId, run.caseId, logger)
        } catch (e: NonTransientAiException) {
            emitProviderErrorAndFinishEvents(run.agent, e, run.namespaceId, run.caseId, logger)
        } catch (e: ConfirmationConfigurationException) {
            // DI wiring bug: loud in the logs, and a WarnEvent so the case lifecycle still terminates.
            logger.error(e) { "AgentAdvanced confirmation flow misconfigured for case ${run.caseId}" }
            emit(WarnEvent(namespaceId = run.namespaceId, caseId = run.caseId, message = "Confirmation flow misconfigured: ${e.message}"))
        } catch (e: ToolNotFoundException) {
            // Tool registry desync or hallucinated tool name: ops-relevant, so logged as an error.
            logger.error(e) { "AgentAdvanced received an intention referencing an unknown tool for case ${run.caseId}" }
            emit(WarnEvent(namespaceId = run.namespaceId, caseId = run.caseId, message = "Unknown tool referenced: ${e.message}"))
        } catch (e: CancellationException) {
            // The run was stopped or its collector stopped collecting: emitting from here is forbidden.
            throw e
        } catch (e: Exception) {
            // A stop of the case surfaces here as an exception: ensureActive() turns it back into a cancellation.
            currentCoroutineContext().ensureActive()
            handleGenericAgentException(run.agent, e, run.namespaceId, run.caseId, logger)
        }
    }

    private suspend fun pass(run: AgentRun): StepResult {
        for (step in steps) {
            val result = step.apply(run)
            if (result != StepResult.NotApplicable) {
                logger.trace { "[${run.agent.name}] step '${step.name}' -> $result" }
                return result
            }
        }
        return inference.infer(run, ::checkBeforeIntention)
    }

    /** First step that stops wins; otherwise the hints of every step are joined. */
    private suspend fun checkBeforeIntention(run: AgentRun): IntentionCheck {
        val hints = mutableListOf<String>()
        for (step in steps) {
            when (val check = step.beforeIntention(run)) {
                is IntentionCheck.Stop -> return check
                is IntentionCheck.Proceed -> check.hint?.let(hints::add)
            }
        }
        return IntentionCheck.Proceed(hints.takeIf { it.isNotEmpty() }?.joinToString("\n\n"))
    }

    companion object : KLogging()
}
