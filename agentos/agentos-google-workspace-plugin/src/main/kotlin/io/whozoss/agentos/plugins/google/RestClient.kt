package io.whozoss.agentos.plugins.google

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * The Google REST APIs as the gateways use them: one JSON answer per request, checked before it is parsed.
 *
 * A status other than 200 becomes a stable code with the bare HTTP number, never the body, a URL or a header. An
 * answer that is not a JSON object, or is larger than [GoogleRequest.METADATA_MAX_BYTES], is `UPSTREAM_ERROR`.
 */
internal class RestClient(private val transport: GoogleTransport, private val token: String) {
    private val mapper = jacksonObjectMapper()

    /** The raw answer of [request] (a file content, for instance), refused unless its status is 200. */
    fun raw(request: GoogleRequest): GoogleResponse = transport.send(request, token).also { requireOk(it) }

    fun send(request: GoogleRequest): JsonNode {
        val response = raw(request)
        requireGoverned(response.contentType.substringBefore(';').trim() == "application/json" && response.body.size <= GoogleRequest.METADATA_MAX_BYTES, "UPSTREAM_ERROR")
        return mapper.readTree(response.text).also { requireGoverned(it.isObject, "UPSTREAM_ERROR") }
    }

    fun get(path: String, query: Map<String, String> = emptyMap()): JsonNode = send(GoogleRequest(path, query))

    companion object {
        fun requireOk(response: GoogleResponse) = when (response.status) {
            200 -> Unit
            404 -> throw Refusal("NOT_FOUND", reason = "HTTP 404")
            else -> throw Refusal("UPSTREAM_ERROR", reason = "HTTP ${response.status}")
        }

        /** A text field that must be there and not blank. */
        fun text(node: JsonNode, key: String): String {
            requireGoverned(node.has(key) && node.get(key).isString && node.get(key).stringValue().isNotBlank(), "UPSTREAM_ERROR")
            return node.get(key).stringValue()
        }

        /** A text field that may be missing; present with another type, the answer is malformed. */
        fun optionalText(node: JsonNode, key: String): String? {
            val value = node.get(key)?.takeUnless { it.isNull } ?: return null
            requireGoverned(value.isString, "UPSTREAM_ERROR")
            return value.stringValue()
        }

        /** A boolean field that may be missing (false); present with another type, the answer is malformed. */
        fun flag(node: JsonNode, key: String): Boolean {
            val value = node.get(key)?.takeUnless { it.isNull } ?: return false
            requireGoverned(value.isBoolean, "UPSTREAM_ERROR")
            return value.booleanValue()
        }

        /** The items of a list field, each an object; a missing field is an empty list. */
        fun objects(node: JsonNode, key: String): List<JsonNode> {
            val value = node.get(key)?.takeUnless { it.isNull } ?: return emptyList()
            // values(): in Jackson 3, .all/.map called on the JsonNode itself apply to the node, not to its items.
            requireGoverned(value.isArray && value.values().all { it.isObject }, "UPSTREAM_ERROR")
            return value.values().toList()
        }

        /** A list of texts that may be missing (empty). */
        fun texts(node: JsonNode, key: String): List<String> {
            val value = node.get(key)?.takeUnless { it.isNull } ?: return emptyList()
            requireGoverned(value.isArray && value.values().all { it.isString }, "UPSTREAM_ERROR")
            return value.values().map { it.stringValue() }
        }

        /** The cursor of the next page, as Google gives it; [Paging] checks it. */
        fun cursor(page: JsonNode): String? = page.get("nextPageToken")?.takeUnless { it.isNull }?.let {
            requireGoverned(it.isString, "UPSTREAM_ERROR")
            it.stringValue()
        }
    }
}
