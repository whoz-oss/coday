package io.whozoss.agentos.caseDebugExport

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.databind.node.TextNode
import io.whozoss.agentos.configFile.credentialParameters

/** What replaces a credential in the parameters of an exported integration. */
internal const val REDACTED = "<redacted>"

/**
 * The [parameters] of an integration with every value that looks like a credential replaced by [REDACTED], and the
 * dotted paths of those values (`env.GITHUB_PERSONAL_ACCESS_TOKEN`, `headers.X-API-Key`).
 *
 * The rule is the one config files follow ([credentialParameters]): a key that contains a credential word, or a
 * value shaped like a known token. The paths are built exactly as that function builds them, so each one it reports
 * is found again here. [parameters] itself is left untouched.
 */
internal fun redactCredentials(parameters: JsonNode?): Pair<JsonNode?, List<String>> {
    val paths = credentialParameters(parameters)
    if (parameters == null || paths.isEmpty()) return parameters to paths
    val targets = paths.toSet()

    fun walk(
        node: JsonNode,
        path: String,
    ): JsonNode =
        when {
            node.isObject -> {
                val copy = (node as ObjectNode).objectNode()
                node.properties().forEach { (key, value) -> copy.set<JsonNode>(key, walk(value, if (path.isEmpty()) key else "$path.$key")) }
                copy
            }
            node.isArray -> {
                val copy = (node as ArrayNode).arrayNode()
                node.forEachIndexed { index, value -> copy.add(walk(value, "$path[$index]")) }
                copy
            }
            node.isTextual && path in targets -> TextNode(REDACTED)
            else -> node
        }
    return walk(parameters, "") to paths
}
