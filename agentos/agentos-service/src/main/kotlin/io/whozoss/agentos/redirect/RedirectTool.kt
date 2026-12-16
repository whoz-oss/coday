package io.whozoss.agentos.redirect

import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.handoff.AgentCatalogRenderer
import io.whozoss.agentos.handoff.AgentHandoffTool
import io.whozoss.agentos.handoff.ReachableAgent
import io.whozoss.agentos.handoff.named
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult

/**
 * Internal tool that redirects the current case run to another agent.
 *
 * The LLM names a target agent among [eligibleAgents], resolved for the current namespace and whitelist patterns. As
 * an [AgentHandoffTool], the tool does not list them in its description: the run's instructions do, in their
 * [AgentCatalogRenderer.SECTION_TITLE] section, and the description points there. A name that differs from an
 * agent's only in case redirects to that agent; a name outside [eligibleAgents] is refused with the names the tool
 * accepts.
 *
 * ## Execution contract
 *
 * [execute] returns a human-readable error string when the requested agent is unknown
 * or the input is null. The LLM receives this string and can correct its call or surface it
 * as a plain message to the user.
 *
 * On the happy path, [execute] throws [AgentInterrupt.Redirect] — a control-flow signal:
 * - The [io.whozoss.agentos.agent.AgentSimple] wrapper emits [ToolRequestEvent] and
 *   [ToolResponseEvent] (success=true) **before** calling [execute], so traces are
 *   always complete regardless of the exception.
 * - [io.whozoss.agentos.agent.AgentSimple.run] catches [AgentInterrupt]
 *   before the generic error handler and emits [AgentSelectedEvent] + [AgentFinishedEvent].
 *
 * @param configName The [IntegrationConfig.name] used as tool-name prefix.
 * @param eligibleAgents Agents available for redirection in this namespace, already
 *   filtered by the whitelist patterns from the integration config.
 */
class RedirectTool(
    configName: String?,
    val eligibleAgents: List<ReachableAgent>,
) : StandardTool<RedirectTool.Input>,
    AgentHandoffTool {
    data class Input(val agentName: String)

    override val name: String = configName?.let { "${it}__redirect" } ?: "redirect"

    override val reachableAgents: List<ReachableAgent> get() = eligibleAgents

    override val catalogUsage: String = "hands this conversation over to one of them"

    override val description: String = when {
        eligibleAgents.isEmpty() ->
            "No other agents are currently available for redirection. Do not attempt to delegate — handle the request yourself or inform the user that no other agent can address it."
        else -> """
            Route the current request to another agent.
            The agents you can redirect to are listed in the "${AgentCatalogRenderer.SECTION_TITLE}" section of your instructions.
            Only use this tool if at least one of them is clearly relevant to the user's request.
            If no available agent is relevant, do NOT call this tool — instead, respond directly to the user explaining that no agent can handle the request.
        """.trimIndent()
    }

    override val inputSchema: String = """
        {
          "type": "object",
          "properties": {
            "agentName": {
              "type": "string",
              "description": "Exact name of the agent to redirect to, as listed in the \"${AgentCatalogRenderer.SECTION_TITLE}\" section of your instructions."
            }
          },
          "required": ["agentName"]
        }
    """.trimIndent()

    override val version: String = "1.0.0"
    override val paramType: Class<Input> = Input::class.java

    /**
     * Validates the requested agent and throws [AgentInterrupt.Redirect] to hand off.
     *
     * Returns a human-readable error string when [input] is null or when the requested
     * agent name is not in [eligibleAgents], naming the agents it accepts so the LLM can correct its call. The
     * caller ([io.whozoss.agentos.agent.AgentSimple]'s tool callback
     * wrapper) emits [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent] and
     * [io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent] before invoking [executeWithJson],
     * so traces are complete before the exception propagates.
     */
    override suspend fun execute(input: Input?, context: ToolContext): ToolExecutionResult {
        val target = input?.agentName
        val agent = target?.let(eligibleAgents::named)
        return when {
            target == null -> ToolExecutionResult.error("Agent name is required.", errorType = "MISSING_INPUT")
            agent == null -> ToolExecutionResult.error(unknownAgentMessage(target), errorType = "NOT_FOUND")
            else -> throw AgentInterrupt.Redirect(agent.name)
        }
    }

    private fun unknownAgentMessage(target: String): String =
        when {
            eligibleAgents.isEmpty() -> "Agent '$target' does not exist: no agent is available for redirection."
            else -> "Agent '$target' does not exist. Agents you can redirect to: ${eligibleAgents.joinToString(", ") { it.name }}."
        }
}
