package io.whozoss.durable.tracker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.pipeline.Scrubber
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter

/** A ticket as read from a search answer: only what the pipeline needs. */
data class JiraIssue(
    val key: String,
    val summary: String = "",
    val status: String? = null,
    val priority: String? = null,
    val assignee: String? = null,
    val description: String? = null,
    val issueType: String? = null,
    val components: List<String> = emptyList(),
    val labels: List<String> = emptyList(),
    val created: Instant? = null,
    val updated: Instant? = null,
)

/**
 * What a search answer said. [recognised]: a JSON `issues` array was found (even an empty one), so the answer is
 * trusted to be the complete list (a plain text answer never is). [more]: the answer says there are more tickets
 * than it returned.
 */
data class ParsedSearch(val issues: List<JiraIssue>, val recognised: Boolean, val more: Boolean)

data class JiraTransition(val id: String, val name: String, val to: String?)

/**
 * Tolerant reading of Jira answers: the readers of the Atlassian MCP answers (`{"data": {...}}` envelope included) and
 * the fallback of [RestJiraApi] when its strict reading of the API's JSON fails.
 * Every reader accepts a JSON document (`structuredOutput`, or text holding JSON, possibly wrapped) and, for a search,
 * a plain text list of keys.
 */
internal class JiraJson(private val mapper: ObjectMapper = ObjectMapper(), private val yaml: YAMLMapper = YAMLMapper()) {
    /**
     * The JSON documents an answer holds: its structured output, the JSON of its text (possibly wrapped in prose),
     * and any JSON embedded in a `text` leaf (MCP content blocks: `{"content":[{"type":"text","text":"{...}"}]}`).
     */
    fun trees(result: AppToolResult): List<JsonNode> {
        val out = mutableListOf<JsonNode>()
        result.structuredOutput?.takeIf { it.isObject || it.isArray }?.let { out.add(it) }
        val text = result.output.trim()
        parse(text)?.let { out.add(it) }
        if (out.isEmpty()) {
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start in 0 until end) parse(text.substring(start, end + 1))?.let { out.add(it) }
        }
        out.toList().forEach { embedded(it, out) }
        return out
    }

    /** The first JSON document of an answer. */
    fun tree(result: AppToolResult): JsonNode? = trees(result).firstOrNull()

    private fun embedded(node: JsonNode, out: MutableList<JsonNode>) {
        if (node.isObject) {
            val text = node.get("text")?.takeIf { it.isTextual }?.textValue()?.trim()
            if (text != null) parse(text)?.let { parsed -> out.add(parsed) }
        }
        children(node).forEach { embedded(it, out) }
    }

    private fun parse(text: String): JsonNode? {
        if (text.startsWith("{") || text.startsWith("[")) {
            runCatching { mapper.readTree(text) }.getOrNull()?.let { return it }
        }
        if (text.contains(':') && !text.startsWith("Found ")) {
            return runCatching { yaml.readTree(text) }.getOrNull()?.takeIf { it.isObject || it.isArray }
        }
        return null
    }

    fun search(result: AppToolResult): ParsedSearch {
        val found = trees(result).firstNotNullOfOrNull { root -> issuesHolder(root)?.let { Triple(root, it.first, it.second) } }
        if (found != null) {
            val (root, holder, array) = found
            // The paging fields sit next to `issues`, so in the object that holds it (inside a `data` envelope, say);
            // the outer root is still read, as it always was.
            val more = hasMore(holder, array.size()) || (holder !== root && hasMore(root, array.size()))
            return ParsedSearch(array.mapNotNull { issueOf(it) }, recognised = true, more = more)
        }
        // Plain text: only lines that START with a ticket key count (a key quoted in a description does not)...
        val keys = linkedMapOf<String, String>()
        result.output.lineSequence().forEach { line ->
            TEXT_LINE.matchEntire(line)?.let { keys.putIfAbsent(it.groupValues[1], it.groupValues[2].trim()) }
        }
        // ...unless the text has no such line (one-line answer): then every distinct key found, with no summary.
        if (keys.isEmpty()) KEY_ANYWHERE.findAll(result.output).forEach { keys.putIfAbsent(it.value, "") }
        return ParsedSearch(keys.map { JiraIssue(it.key, it.value) }, recognised = false, more = false)
    }

    fun transitions(result: AppToolResult): List<JiraTransition> {
        val array = trees(result).firstNotNullOfOrNull { transitionsArray(it) } ?: return emptyList()
        return array.mapNotNull { transition(it) }
    }

    /** One entry of a transitions list: its id (text or number), its name and the status it leads to. */
    fun transition(node: JsonNode): JiraTransition? {
        val name = node.path("name").textValue()?.takeIf { it.isNotBlank() } ?: return null
        val id = node.path("id").let { if (it.isTextual) it.textValue() else if (it.isNumber) it.asText() else null }
            ?: return null
        return JiraTransition(id, name, named(node.path("to")))
    }

    fun statusName(result: AppToolResult): String? = trees(result).firstNotNullOfOrNull { findStatus(it) }

    /** One ticket of a search answer (`{key, fields: {...}}`). */
    fun issue(node: JsonNode): JiraIssue? = issueOf(node)

    /** The status name of a ticket document (`{fields: {status: {name}}}`). */
    fun statusOf(issue: JsonNode): String? = named(issue.path("fields").path("status"))

    // ---------------------------------------------------------------------------------------

    private fun hasMore(node: JsonNode, size: Int): Boolean =
        node.isObject && (
            node.path("isLast").let { it.isBoolean && !it.booleanValue() } ||
                node.path("nextPageToken").asText("").isNotBlank() ||
                node.path("total").asInt(0) > size
            )

    /** The `issues` array found at any depth, with the node that directly holds it (the array itself when it is bare). */
    private fun issuesHolder(node: JsonNode): Pair<JsonNode, JsonNode>? {
        if (node.isObject) {
            val direct = node.get("issues")
            if (direct != null) {
                if (direct.isArray) return node to direct
                if (direct.isObject) direct.get("nodes")?.takeIf { it.isArray }?.let { return node to it }
            }
        }
        if (node.isArray && node.any { issueKey(it) != null }) return node to node
        return children(node).firstNotNullOfOrNull { issuesHolder(it) }
    }

    private fun transitionsArray(node: JsonNode): JsonNode? {
        if (node.isObject) node.get("transitions")?.takeIf { it.isArray }?.let { return it }
        if (node.isArray && node.any { it.isObject && it.has("id") && it.has("name") }) return node
        return children(node).firstNotNullOfOrNull { transitionsArray(it) }
    }

    private fun findStatus(node: JsonNode): String? {
        if (node.isObject) {
            node.get("fields")?.get("status")?.let { named(it) }?.let { return it }
            node.get("status")?.let { named(it) }?.let { return it }
        }
        return children(node).firstNotNullOfOrNull { findStatus(it) }
    }

    private fun children(node: JsonNode): List<JsonNode> = when {
        node.isObject -> node.elements().asSequence().toList()
        node.isArray -> node.toList()
        else -> emptyList()
    }

    private fun issueKey(node: JsonNode): String? = node.path("key").textValue()?.takeIf { KEY.matches(it) }

    private fun issueOf(node: JsonNode): JiraIssue? {
        val key = issueKey(node) ?: return null
        val fields = node.path("fields").takeIf { it.isObject } ?: node
        return JiraIssue(
            key = key,
            summary = plain(fields.path("summary")).trim(),
            status = named(fields.path("status")),
            priority = named(fields.path("priority")),
            assignee = person(fields.path("assignee"))?.let { Scrubber.scrub(it) },
            description = plain(fields.path("description")).trim().takeIf { it.isNotEmpty() },
            issueType = named(fields.path("issuetype")),
            components = fields.path("components").takeIf { it.isArray }?.mapNotNull { named(it) }.orEmpty(),
            labels = fields.path("labels").takeIf { it.isArray }?.mapNotNull { it.textValue()?.takeIf { l -> l.isNotBlank() } }.orEmpty(),
            created = instant(fields.path("created")),
            updated = instant(fields.path("updated")),
        )
    }

    private fun named(node: JsonNode): String? {
        val name = when {
            node.isTextual -> node.textValue()
            node.isObject -> (node.get("name") ?: node.get("displayName"))?.textValue()
            else -> null
        }
        return name?.takeIf { it.isNotBlank() }
    }

    private fun person(node: JsonNode): String? {
        val name = when {
            node.isTextual -> node.textValue()
            node.isObject -> listOf("displayName", "emailAddress", "name").firstNotNullOfOrNull { node.get(it)?.textValue() }
            else -> null
        }
        return name?.takeIf { it.isNotBlank() }
    }

    /** A Jira text field: plain text, or an Atlassian Document Format tree (its text leaves, one block per line). */
    private fun plain(node: JsonNode): String = when {
        node.isNull || node.isMissingNode -> ""
        node.isTextual -> node.textValue()
        node.isObject -> {
            val text = node.get("text")?.takeIf { it.isTextual }?.textValue()
            val content = node.get("content")?.takeIf { it.isArray }
            when {
                text != null -> text
                content != null -> content.joinToString(if (node.path("type").asText() in INLINE_PARENTS) "" else "\n") { plain(it) }
                node.path("type").asText() == "hardBreak" -> "\n"
                else -> ""
            }
        }
        node.isArray -> node.joinToString("\n") { plain(it) }
        else -> ""
    }

    private fun instant(node: JsonNode): Instant? {
        val text = node.textValue()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        runCatching { return Instant.parse(text) }
        runCatching { return OffsetDateTime.parse(text).toInstant() }
        return runCatching { OffsetDateTime.parse(text, JIRA_TIME).toInstant() }.getOrNull()
    }

    companion object {
        val KEY = Regex("[A-Z][A-Z0-9_]+-\\d+")
        private val KEY_ANYWHERE = Regex("\\b[A-Z][A-Z0-9_]+-\\d+\\b")
        private val INLINE_PARENTS = setOf("paragraph", "heading", "codeBlock")

        /** Jira's own format: `2026-01-01T10:00:00.000+0000`. */
        private val JIRA_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss[.SSS]XX")

        private val TEXT_LINE = Regex("^[\\s>*#|\\-•\\d.)(]*\\**\\[?([A-Z][A-Z0-9_]+-\\d+)\\]?\\**[\\s:|\\-–—,]*(.*)$")
    }
}
