package io.whozoss.agentos.handoff

import io.whozoss.agentos.agentConfig.AgentConfig

/**
 * A tool that hands work to other agents of the namespace: delegation to a sub-case, redirection of the
 * conversation.
 *
 * Such a tool does not list its agents in its own description. A run lists every agent it can reach once, in the
 * [AgentCatalogRenderer.SECTION_TITLE] section of its instructions, however many handoff tools reach that agent, and
 * the tool's description points the model to that section. Whoever grants an [AgentHandoffTool] to a run therefore
 * renders that section from it, as [io.whozoss.agentos.agent.AgentServiceImpl] does.
 */
interface AgentHandoffTool {
    /** The name the model calls the tool by. The catalog names it for an agent that only some of the tools reach. */
    val name: String

    /** The agents this tool can reach. */
    val reachableAgents: List<ReachableAgent>

    /**
     * What a call does with one of [reachableAgents], completing the sentence "`<tool name>` …", for example
     * "hands this conversation over to one of them".
     */
    val catalogUsage: String
}

/**
 * The agent the model means by [requested]: the one with that exact name, otherwise the only one with that name
 * ignoring case. Null when none matches, or when several match only ignoring case. The schemas of the handoff tools
 * do not enumerate the names, so a slip in case is resolved here rather than refused.
 */
fun List<ReachableAgent>.named(requested: String): ReachableAgent? =
    firstOrNull { it.name == requested } ?: singleOrNull { it.name.equals(requested, ignoreCase = true) }

/**
 * An agent an [AgentHandoffTool] can reach, as the catalog describes it to the model.
 *
 * @param name Exact agent name, as the tool expects it.
 * @param description What the agent does and when to use it; the catalog lists the agent by name only without it.
 * @param integrations The integrations the agent's configuration names, in the order it declares them. The agent may
 *   get more: the integrations granted to every agent and the default file exchange.
 */
data class ReachableAgent(
    val name: String,
    val description: String?,
    val integrations: List<Integration> = emptyList(),
) {
    /**
     * One integration of a [ReachableAgent].
     *
     * @param name Integration name, as in [AgentConfig.integrations].
     * @param allowedTools The only tools of the integration the agent may use, or null for all of them. An empty list
     *   is an opt-out: the agent gets none, and the catalog leaves the integration out.
     */
    data class Integration(
        val name: String,
        val allowedTools: List<String>?,
    )

    companion object {
        /** The catalog view of [config]. */
        fun of(config: AgentConfig): ReachableAgent =
            ReachableAgent(
                name = config.name,
                description = config.description,
                integrations =
                    config.integrations
                        ?.map { (integrationName, allowedTools) -> Integration(integrationName, allowedTools) }
                        .orEmpty(),
            )
    }
}
