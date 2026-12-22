package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.agent.ToolNotFoundException
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.tool.StandardTool

/**
 * Wraps one tool as an [AgentStep] and carries its whole cycle. On each pass it claims, in this
 * order, the work of the turn that concerns [tool]:
 * 1. the confirmation question a previous run left open about it ([ToolConfirmation.resolve]);
 * 2. the unanswered request that names it: consent first ([ToolConfirmation.gate]), then the call;
 * 3. the intention that names it and has no request yet ([ParameterGenerator]).
 *
 * Work about other tools is left to their own step. The tool is also presented to the LLM
 * through [tools], so an agent only offers the tools it has a step for.
 *
 * Every request gets a response, even when the tool interrupts the run, so the history stays
 * well-formed; the interruption is re-thrown once the response is recorded.
 */
internal class ToolStep(
    private val tool: StandardTool<*>,
    private val confirmation: ToolConfirmation,
    private val parameters: ParameterGenerator,
    private val toolInvoker: ToolInvoker,
) : AgentStep {
    override val name = "tool:${tool.name}"

    override val tools: List<StandardTool<*>> = listOf(tool)

    override suspend fun apply(run: AgentRun): StepResult {
        ToolConfirmation.openConfirmation(run)?.takeIf { it.toolName == tool.name }?.let {
            return confirmation.resolve(run, tool, it)
        }
        run.unansweredToolRequest()?.takeIf { it.toolName == tool.name }?.let { request ->
            return confirmation.gate(run, tool, request).takeIf { it != StepResult.NotApplicable } ?: execute(run, request)
        }
        run.intentionAwaitingParameters()?.takeIf { it.toolName == tool.name }?.let { intention ->
            run.record(parameters.generate(run, tool, intention))
            return StepResult.StateChanged
        }
        return StepResult.NotApplicable
    }

    private suspend fun execute(
        run: AgentRun,
        request: ToolRequestEvent,
    ): StepResult {
        fun response(
            text: String,
            success: Boolean,
            durationMs: Long? = null,
        ) = run.toolResponse(request.toolRequestId, request.toolName, text, success, durationMs)

        val context = toolInvoker.contextFor(tool.name, run.namespaceId, request.toolRequestId)
        when (val invocation = toolInvoker.invoke(tool, request.args, context)) {
            is ToolInvocation.Completed -> {
                run.record(run.toolResponse(request, invocation))
            }

            is ToolInvocation.Failed -> {
                run.record(response("Error executing tool: ${invocation.error.message}", false, invocation.durationMs))
            }

            is ToolInvocation.Interrupted -> {
                val text =
                    when (val interrupt = invocation.interrupt) {
                        is AgentInterrupt.Redirect -> "Redirecting to agent '${interrupt.targetAgentName}'."
                        is AgentInterrupt.AwaitAnswer -> "Waiting for the user's answer."
                    }
                run.record(response(text, success = true))
                throw invocation.interrupt
            }
        }
        return StepResult.StateChanged
    }
}

/**
 * Safety net placed after every [ToolStep]: work that none of them claimed concerns a tool
 * this agent does not have.
 * - an open confirmation question is closed for good, so it is not picked up on every run;
 * - an unanswered request gets an error response, so the history stays well-formed;
 * - an intention naming the tool ends the run with a warning ([ToolNotFoundException]).
 */
internal class UnknownToolStep(
    private val confirmation: ToolConfirmation,
) : AgentStep {
    override val name = "unknown-tool"

    override suspend fun apply(run: AgentRun): StepResult {
        ToolConfirmation.openConfirmation(run)?.let { return confirmation.closeOrphan(run, it) }
        run.unansweredToolRequest()?.let { request ->
            run.record(run.toolResponse(request.toolRequestId, request.toolName, "Tool not found: ${request.toolName}", success = false))
            return StepResult.StateChanged
        }
        run.intentionAwaitingParameters()?.let { throw ToolNotFoundException(it.toolName) }
        return StepResult.NotApplicable
    }
}
