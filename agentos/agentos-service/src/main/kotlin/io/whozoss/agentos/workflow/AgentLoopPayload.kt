package io.whozoss.agentos.workflow

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper

/**
 * SEARCH configuration: which tool to call and what parameters to pass.
 *
 * @param tool   Name of the Search tool to invoke (e.g. "SearchTalents").
 * @param params Opaque JSON block passed verbatim to the Search tool.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class AgentLoopSearch(
    val tool: String,
    val params: JsonNode?,
)

/**
 * Parsed representation of the JSON payload of a loop run, taken from the `flowConfiguration` of the start message or
 * from the `loopConfig` of the agent; [io.whozoss.agentos.agent.AgentLoop] decides which one runs.
 *
 * Expected JSON format:
 * ```json
 * {
 *   "search": {
 *     "tool": "SearchTalents",
 *     "params": { "endDatePeriod": ["THIS_WEEK"], "resolveTargets": ["OWNER"] }
 *   },
 *   "act": {
 *     "agentName": "talent-analyzer",
 *     "prompt": "Review this talent's profile."
 *   }
 * }
 * ```
 *
 * @param search Configuration for the SEARCH phase (tool name and parameters).
 * @param act    Configuration for the action to execute per entity.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class AgentLoopPayload(
    val search: AgentLoopSearch,
    val act: AgentLoopAct,
)

/**
 * Configuration for the ACT phase: one case per entity.
 *
 * @param agentName      Name of the agent to invoke for each entity.
 * @param prompt The initial message sent to the agent. The entity context is
 *   forwarded separately via `sessionContext["activeContext"]` rather than via string
 *   substitution — the agent reads the entity identifier from the context block.
 *   Accepts `promptTemplate` as a legacy alias for backward compatibility with existing
 *   agent configs that were created before the field was renamed.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class AgentLoopAct(
    val agentName: String,
    @JsonAlias("promptTemplate")
    val prompt: String,
)

/** A loop payload that is missing or invalid. */
internal class InvalidLoopPayloadException(
    message: String,
    cause: Exception? = null,
) : IllegalArgumentException(message, cause)

/**
 * Parses [node] as an [AgentLoopPayload], the one rule for every loop run (real or test): a blank `search.tool` or
 * `act.agentName` is invalid. [source] says where the payload comes from, for the error message.
 *
 * @throws InvalidLoopPayloadException when [node] is not a valid payload.
 */
internal fun parseLoopPayload(
    objectMapper: ObjectMapper,
    node: JsonNode,
    source: String,
): AgentLoopPayload =
    try {
        val payload = objectMapper.treeToValue(node, AgentLoopPayload::class.java)
        if (payload.search.tool.isBlank()) throw InvalidLoopPayloadException("The $source has a blank 'search.tool' field.")
        if (payload.act.agentName.isBlank()) throw InvalidLoopPayloadException("The $source has a blank 'act.agentName' field.")
        payload
    } catch (e: InvalidLoopPayloadException) {
        throw e
    } catch (e: Exception) {
        throw InvalidLoopPayloadException(
            "The $source could not be parsed as a valid AgentLoopPayload: ${e.message}",
            e,
        )
    }
