package io.whozoss.agentos.handoff

import mu.KLogging
import java.util.Locale

/**
 * Renders the [SECTION_TITLE] section of a run's instructions: the agents its [AgentHandoffTool]s can reach, listed
 * once however many of them reach an agent.
 *
 * The list lives in the instructions rather than in the tools' descriptions so that it is sent once, and so that
 * editing an agent's description leaves the tool definitions, which come first in the provider's prompt cache,
 * untouched.
 */
object AgentCatalogRenderer : KLogging() {
    const val SECTION_TITLE = "## Available Agents"

    /** A description longer than this is cut at a word boundary. It still reads as a sentence or two. */
    internal const val MAX_DESCRIPTION_CHARS = 1_536

    /**
     * Above this size (about 15,000 tokens) the section is logged as a warning: it is sent on every model call of
     * the run. Nothing is cut: the agents stay reachable, and the remedy (shorter descriptions, narrower selectors)
     * is the configuration's.
     */
    internal const val WARNING_CHARS = 60_000

    /**
     * Builds the section for [tools], or null when they reach no agent. The section starts with its title: whoever
     * appends it to other instructions separates them.
     *
     * One line per agent, sorted by name so the prompt prefix stays stable:
     * `- name: description (integrations: A, B [tool1, tool2])`. The integrations are those the agent's configuration
     * names, an integration restricted to some tools lists them; those every agent gets are not repeated on each line.
     * [callingAgentName] is marked `(you)`: delegating to oneself starts a copy that does not see this conversation.
     * When several tools reach agents, an agent only some of them reach names those tools.
     */
    fun buildBlock(
        tools: List<AgentHandoffTool>,
        callingAgentName: String,
    ): String? {
        val handoffTools = tools.filter { it.reachableAgents.isNotEmpty() }.sortedBy { it.name }
        val agents =
            handoffTools
                .flatMap { it.reachableAgents }
                .distinctBy { it.name }
                .sortedWith(compareBy<ReachableAgent> { it.name.lowercase(Locale.ROOT) }.thenBy { it.name })
        return when {
            agents.isEmpty() -> {
                null
            }

            else -> {
                buildString {
                    appendLine(SECTION_TITLE)
                    appendLine()
                    appendLine(
                        "Agents you can hand work to, with what each one does and the integrations it declares " +
                            "(integrations every agent gets are not listed).",
                    )
                    handoffTools.forEach { tool -> appendLine("`${tool.name}` ${tool.catalogUsage}.") }
                    appendLine()
                    agents.forEach { agent -> appendLine(line(agent, callingAgentName, handoffTools)) }
                }.trimEnd().also { block -> warnIfLarge(block, agents.size, callingAgentName) }
            }
        }
    }

    private fun line(
        agent: ReachableAgent,
        callingAgentName: String,
        handoffTools: List<AgentHandoffTool>,
    ): String {
        val self =
            when (agent.name) {
                callingAgentName -> " (you)"
                else -> ""
            }
        val description = agent.description?.let(::normalizedDescription)?.let { ": $it" }.orEmpty()
        val integrations =
            agent.integrations
                .filter { it.allowedTools?.isEmpty() != true }
                .takeIf { it.isNotEmpty() }
                ?.joinToString(", ", prefix = " (integrations: ", postfix = ")") { integration ->
                    when (val allowed = integration.allowedTools) {
                        null -> integration.name
                        else -> "${integration.name} [${allowed.joinToString(", ")}]"
                    }
                }.orEmpty()
        val reachingTools = handoffTools.filter { tool -> tool.reachableAgents.any { it.name == agent.name } }
        val onlyVia =
            when {
                reachingTools.size < handoffTools.size -> " [only via ${reachingTools.joinToString(", ") { it.name }}]"
                else -> ""
            }
        return "- ${agent.name}$self$description$integrations$onlyVia"
    }

    /**
     * On one line, and cut after a whole word with an ellipsis when longer than [MAX_DESCRIPTION_CHARS]. A text with
     * no space to cut at is cut at the limit, never between the two halves of a character: a lone surrogate makes
     * the provider refuse the whole request.
     */
    private fun normalizedDescription(description: String): String? {
        val flat = description.replace(WHITESPACE, " ").trim()
        return when {
            flat.isEmpty() -> {
                null
            }

            flat.length <= MAX_DESCRIPTION_CHARS -> {
                flat
            }

            else -> {
                val cut =
                    flat.lastIndexOf(' ', MAX_DESCRIPTION_CHARS).takeIf { it > 0 }
                        ?: characterBoundaryAtOrBefore(flat, MAX_DESCRIPTION_CHARS)
                flat.substring(0, cut).trimEnd() + "…"
            }
        }
    }

    private fun characterBoundaryAtOrBefore(
        text: String,
        index: Int,
    ): Int =
        when {
            Character.isHighSurrogate(text[index - 1]) -> index - 1
            else -> index
        }

    private fun warnIfLarge(
        block: String,
        agentCount: Int,
        callingAgentName: String,
    ) {
        if (block.length > WARNING_CHARS) {
            logger.warn {
                "Agent catalog of '$callingAgentName' is ${block.length} characters for $agentCount agents (over " +
                    "$WARNING_CHARS), sent on every model call of its runs. Shorten the agents' descriptions, or " +
                    "narrow its subAgents or REDIRECT agents."
            }
        }
    }

    private val WHITESPACE = Regex("\\s+")
}
