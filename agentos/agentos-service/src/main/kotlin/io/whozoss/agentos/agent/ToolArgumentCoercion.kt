package io.whozoss.agentos.agent

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.JsonNodeType
import com.fasterxml.jackson.databind.node.ObjectNode
import mu.KLogging

/**
 * Repairs the arguments of a call to [toolName] where the model sent an array or an object as JSON text
 * (`{"edits":"[{...}]"}` instead of `{"edits":[{...}]}`). The tool's deserialization rejects such a call, and the
 * model then has to send the whole call again.
 *
 * Only a top-level property of the tool's input schema is repaired, when its `type` accepts an array or an object
 * but not a string, and only when its text parses to a JSON value of an accepted type. A property declared with
 * `oneOf`, `anyOf`, `allOf` or `$ref`, or without `type`, is left as sent, and so is an input that is not a JSON
 * object. When nothing is repaired, [coerce] returns the input it was given.
 *
 * [AgentSimple] applies it to the input it hands the tool only: the tool request it records, and replays, keeps the
 * arguments as the model sent them.
 */
internal class ToolArgumentCoercion(
    private val toolName: String,
    inputSchema: String,
) {
    /** The JSON types each repairable property accepts, among arrays and objects. */
    private val repairable: Map<String, Set<JsonNodeType>> = repairableProperties(inputSchema)

    fun coerce(toolInput: String): String {
        val input = repairable.takeIf { it.isNotEmpty() }?.let { parse(toolInput) as? ObjectNode }
        val repaired =
            input?.let { node ->
                repairable.mapNotNull { (property, accepted) ->
                    parsedStructure(node.get(property), accepted)?.let { value ->
                        node.set<JsonNode>(property, value)
                        property
                    }
                }
            }.orEmpty()
        return when {
            repaired.isEmpty() -> {
                toolInput
            }

            else -> {
                logger.debug { "[AgentSimple] tool '$toolName': parsed the JSON text sent for $repaired" }
                mapper.writeValueAsString(input)
            }
        }
    }

    private fun parsedStructure(
        value: JsonNode?,
        accepted: Set<JsonNodeType>,
    ): JsonNode? =
        value
            ?.takeIf { it.isTextual }
            ?.let { parse(it.asText()) }
            ?.takeIf { it.nodeType in accepted }

    companion object : KLogging() {
        /**
         * Trailing tokens fail the parse: `[1] and more` is text, not an array. Decimals are read exactly, so that the
         * arguments left as sent keep their value when the input is written back.
         */
        private val mapper =
            ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .setNodeFactory(JsonNodeFactory.withExactBigDecimals(true))

        private val STRUCTURES = mapOf("array" to JsonNodeType.ARRAY, "object" to JsonNodeType.OBJECT)

        private val COMPOSITIONS = listOf("oneOf", "anyOf", "allOf", "\$ref")

        private fun parse(json: String): JsonNode? = runCatching { mapper.readTree(json) }.getOrNull()

        private fun repairableProperties(inputSchema: String): Map<String, Set<JsonNodeType>> =
            parse(inputSchema)
                ?.get("properties")
                ?.properties()
                ?.mapNotNull { (property, schema) -> acceptedStructures(schema)?.let { property to it } }
                ?.toMap()
                .orEmpty()

        /** The structures [schema] accepts, or null when the property is not repairable. */
        private fun acceptedStructures(schema: JsonNode): Set<JsonNodeType>? {
            val type = schema.get("type")
            val types =
                when {
                    type == null -> emptyList()
                    type.isArray -> type.map { it.asText() }
                    else -> listOf(type.asText())
                }
            return when {
                "string" in types || COMPOSITIONS.any { schema.has(it) } -> null
                else -> types.mapNotNull { STRUCTURES[it] }.toSet().takeIf { it.isNotEmpty() }
            }
        }
    }
}
