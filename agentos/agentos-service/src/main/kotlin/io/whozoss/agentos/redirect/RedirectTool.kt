package io.whozoss.agentos.redirect

import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult

/**
 * Internal tool that redirects the current case run to another agent.
 *
 * The LLM selects a target agent by name from the enum declared in [inputSchema].
 * The schema is built at construction time from the list of [eligibleAgents] resolved
 * for the current namespace and whitelist patterns — the LLM can only name agents
 * that actually exist and are accessible.
 *
 * ## Execution contract
 *
 * [execute] returns a human-readable error string when the requested agent is unknown
 * or the input is null. The LLM receives this string and can surface it as a plain
 * message to the user (e.g. "This agent does not exist.").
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
    val eligibleAgents: List<EligibleAgent>,
) : StandardTool<RedirectTool.Input> {
    data class Input(val agentName: String)

    /**
     * One integration available to an eligible agent, optionally restricted to a
     * specific set of tool names.
     *
     * @param name Integration name (matches [IntegrationConfig.name] or
     *   [ToolPlugin.integrationType] for config-less plugins).
     * @param allowedTools When non-null, only these tool names (or suffixes for
     *   multi-instance tools) are available. When null, all tools of the integration
     *   are available — the list is omitted from the prompt in that case.
     */
    data class Integration(val name: String, val allowedTools: List<String>?)

    /**
     * A resolved agent that the LLM may redirect to.
     *
     * @param name Exact agent name as stored in [AgentConfig.name].
     * @param description Human-readable description injected into the tool schema
     *   so the LLM can reason about which agent to choose without a separate list call.
     * @param integrations Integrations available to this agent, derived from
     *   [AgentConfig.integrations]. Empty when the agent has no restriction (all
     *   namespace tools). Each entry may optionally carry a tool whitelist.
     */
    data class EligibleAgent(
        val name: String,
        val description: String?,
        val integrations: List<Integration> = emptyList(),
    )

    override val name: String = configName?.let { "${it}__redirect" } ?: "redirect"

    override val description: String = when {
        eligibleAgents.isEmpty() ->
            "No other agents are currently available for redirection. Do not attempt to delegate — handle the request yourself or inform the user that no other agent can address it."
        else -> buildString {
            appendLine("Route the current request to another agent.")
            appendLine("Only use this tool if at least one of the available agents below is clearly relevant to the user's request.")
            appendLine("If no available agent is relevant, do NOT call this tool — instead, respond directly to the user explaining that no agent can handle the request.")
            appendLine("Available agents:<AvailableAgents>")
            eligibleAgents.forEach { agent ->
                val desc = agent.description?.takeIf { it.isNotBlank() }
                when (desc) {
                    null -> appendLine("  - ${agent.name}")
                    else -> appendLine("  - ${agent.name}: $desc")
                }
                if (agent.integrations.isNotEmpty()) {
                    appendLine("    Integrations:")
                    agent.integrations.forEach { integration ->
                        when (val tools = integration.allowedTools) {
                            null -> appendLine("      - ${integration.name}")
                            else -> appendLine("      - ${integration.name}: ${tools.joinToString(", ")}")
                        }
                    }
                }
            }
            appendLine("</AvailableAgents>")
        }.trimEnd()
    }

    override val inputSchema: String = buildString {
        val names = eligibleAgents.joinToString(", ") { "\"${it.name}\"" }
        append("""
            {
              "type": "object",
              "properties": {
                "agentName": {
                  "type": "string",
                  "description": "Name of the agent to redirect to.",
                  "enum": [$names]
                }
              },
              "required": ["agentName"]
            }
        """.trimIndent())
    }

    override val version: String = "1.0.0"

    /** Hands the turn to another agent of the same case, which reads the same events (and the same taint). */
    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.READ
    override val paramType: Class<Input> = Input::class.java

    /**
     * Validates the requested agent and throws [AgentInterrupt.Redirect] to hand off.
     *
     * Returns a human-readable error string when [input] is null or when the requested
     * agent name is not in [eligibleAgents]. The LLM receives this string as the
     * [io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent] content and can surface it
     * as a plain-language message to the user (e.g. "This agent does not exist.").
     *
     * Throws [AgentInterrupt.Redirect] on the happy path — this is a control-flow signal,
     * not an error. The caller ([io.whozoss.agentos.agent.AgentSimple]'s tool callback
     * wrapper) emits [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent] and
     * [io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent] before invoking [executeWithJson],
     * so traces are complete before the exception propagates.
     */
    override suspend fun execute(input: Input?, context: ToolContext): ToolExecutionResult {
        val target = input?.agentName
        return when {
            target == null -> ToolExecutionResult.error("Agent name is required.", errorType = "MISSING_INPUT")
            eligibleAgents.none { it.name == target } -> ToolExecutionResult.error("Agent does not exist.", errorType = "NOT_FOUND")
            else -> throw AgentInterrupt.Redirect(target)
        }
    }
}
