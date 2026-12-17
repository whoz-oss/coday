package io.whozoss.agentos.scheduledPrompt

import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode

private val MAP_TYPE = object : TypeReference<Map<String, Any?>>() {}

/**
 * The stored flow configuration of a scheduled prompt with [prompt] as its `act.prompt`, as a plain map (what a
 * persisted message context holds). The content is not parsed here: a malformed one is left to the loop agent, which
 * aborts the run.
 *
 * Shared by the scheduler, which hands it over to the loop agent, and by the test run, which must hand over exactly
 * the same thing.
 *
 * @throws IllegalStateException when [stored] is not a JSON object.
 */
internal fun ObjectMapper.flowConfigurationWithPrompt(
    stored: JsonNode,
    prompt: String,
): Map<String, Any?> {
    val copy = stored.deepCopy<JsonNode>() as? ObjectNode ?: error("flowConfiguration must be a JSON object")
    (copy.get("act") as? ObjectNode ?: copy.putObject("act")).put("prompt", prompt)
    return convertValue(copy, MAP_TYPE)
}
