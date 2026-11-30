package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import org.yaml.snakeyaml.Yaml
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap

/**
 * Datadog read through the namespace's Datadog MCP integration in AgentOS (app tool calls), with the
 * watch owner's stored OAuth connection: no API key in coday-durable.
 *
 * The official Datadog MCP server documents its tools but not their payloads, and its tools are still
 * changing, so this client is lenient on both sides:
 * - payloads are built from the tool's input schema as AgentOS reports it (parameter names for the
 *   dashboard id, the time window, the page size, the cursor; ISO or epoch times);
 * - answers are read as JSON, YAML or a text table, and the dashboard / the log list is looked for
 *   anywhere in the tree (API shapes and flat rows both work).
 * A failure carries the start of the tool's answer, to adapt quickly on a first real run.
 */
class McpDatadogClient(
    properties: DurableProperties,
    private val tools: AppTools,
    private val connections: AppConnections,
    private val mapper: ObjectMapper,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : DatadogClient {
    private val props = properties.datadog
    /** Input schema `properties` per namespace and tool, read once from AgentOS. */
    private val schemas = ConcurrentHashMap<String, JsonNode>()

    private val dashboardTool get() = "${settings.current().datadogIntegration}__${props.dashboardTool}"
    private val logsTool get() = "${settings.current().datadogIntegration}__${props.logsTool}"

    override fun getDashboard(dashboardId: String, access: DatadogAccess): JsonNode {
        val params = schemaProperties(access, dashboardTool)
        val idParam = pick(params, "dashboard_id", "dashboardId", "id") ?: "dashboard_id"
        val result = call(access, dashboardTool, mapOf(idParam to dashboardId))
        val tree = toTree(result)
        return findDashboard(tree)
            ?: error("No dashboard definition (widgets) in the answer of $dashboardTool: ${result.text.take(400)}")
    }

    override fun searchLogs(query: String, from: Instant, to: Instant, maxEvents: Int, access: DatadogAccess): LogPage {
        val params = schemaProperties(access, logsTool)
        val events = mutableListOf<LogEvent>()
        var cursor: String? = null
        var truncated: Boolean
        val cursorParam = pick(params, "cursor", "page_cursor", "next_cursor", "after")
        do {
            val pageSize = minOf(props.mcpPageSize, maxEvents - events.size)
            val payload = logsPayload(params, query, from, to, pageSize, cursor?.takeIf { cursorParam != null }, cursorParam)
            val result = call(access, logsTool, payload)
            val tree = toTree(result)
            val page = parseLogs(tree)
                ?: if (looksEmpty(result.text)) emptyList()
                else error("No log list in the answer of $logsTool: ${result.text.take(400)}")
            val inWindow = page.filter { !it.timestamp.isBefore(from) && it.timestamp.isBefore(to) }
            events += inWindow
            cursor = tree?.let(::nextCursor)
            truncated = page.size >= pageSize
        } while (cursorParam != null && cursor != null && page.isNotEmpty() && events.size < maxEvents)
        return LogPage(
            events = events.distinctBy { it.id ?: "${it.timestamp}|${it.message}" }.sortedBy { it.timestamp }.take(maxEvents),
            truncated = truncated && (cursorParam == null || cursor != null),
        )
    }

    override fun logExplorerUrl(query: String, from: Instant, to: Instant): String =
        datadogUrl("/logs?query=$query&from_ts=${from.toEpochMilli()}&to_ts=${to.toEpochMilli()}&live=false")

    override fun dashboardUrl(dashboardId: String): String = datadogUrl("/dashboard/$dashboardId")

    private fun datadogUrl(path: String): String {
        val site = settings.current().datadogDefaultSite
        val host = if (site == "datadoghq.com" || site == "datadoghq.eu") "app.$site" else site
        return "https://$host$path"
    }

    private fun call(access: DatadogAccess, tool: String, payload: Map<String, Any?>): AppToolResult {
        require(access.namespaceId.isNotBlank()) { "A namespace is needed to read Datadog through AgentOS" }
        val result = tools.call(access.namespaceId, access.owner, tool, payload)
        if (!result.success) {
            val hint = if (result.errorType == "AUTHORIZATION_REQUIRED") " — connect Datadog from the cockpit's Connections page" else ""
            error("Datadog through AgentOS ($tool) failed: ${result.errorType ?: "ERROR"} ${result.errorMessage ?: result.output.take(300)}$hint")
        }
        return result
    }

    private fun schemaProperties(access: DatadogAccess, tool: String): JsonNode =
        schemas.getOrPut("${access.namespaceId}|$tool") {
            val listed = runCatching { connections.tools(access.namespaceId, access.owner, settings.current().datadogIntegration) }.getOrNull()
            val schema = listed?.firstOrNull { it.path("name").asText() == tool }?.path("inputSchema")?.asText()
            val properties = schema?.let { runCatching { mapper.readTree(it).path("properties") }.getOrNull() }
            // Not cached when unknown (e.g. not connected yet): the next call asks again.
            properties?.takeIf { it.isObject && it.size() > 0 } ?: return mapper.createObjectNode()
        }

    private fun logsPayload(
        params: JsonNode,
        query: String,
        from: Instant,
        to: Instant,
        limit: Int,
        cursor: String?,
        cursorParam: String?,
    ): Map<String, Any?> = buildMap {
        put(pick(params, "query", "filter", "search") ?: "query", query)
        val fromParam = pick(params, "from", "start", "start_time", "from_time", "time_from") ?: "from"
        val toParam = pick(params, "to", "end", "end_time", "to_time", "time_to") ?: "to"
        put(fromParam, timeValue(params.path(fromParam), from))
        put(toParam, timeValue(params.path(toParam), to))
        pick(params, "limit", "max_results", "page_size", "max_logs", "count", "size")?.let { put(it, limit) }
        pick(params, "sort")?.let { sortParam ->
            val choices = params.path(sortParam).path("enum").map { it.asText() }
            put(sortParam, choices.firstOrNull { it.contains("timestamp") && !it.startsWith("-") } ?: choices.firstOrNull() ?: "timestamp")
        }
        if (cursor != null && cursorParam != null) put(cursorParam, cursor)
    }

    private fun timeValue(schema: JsonNode, at: Instant): Any {
        val type = schema.path("type").asText()
        if (type != "integer" && type != "number") return at.toString()
        return if (schema.path("description").asText().contains("milli", ignoreCase = true)) at.toEpochMilli() else at.epochSecond
    }

    private fun pick(params: JsonNode, vararg names: String): String? = names.firstOrNull { params.has(it) }

    /** The tool's answer as a tree: structured output, else its text as JSON, YAML or a table. */
    internal fun toTree(result: AppToolResult): JsonNode? {
        result.structuredOutput?.takeIf { it.isContainerNode && it.size() > 0 }?.let { return it }
        return parseText(result.output)
    }

    internal fun parseText(text: String): JsonNode? {
        // The Datadog MCP envelope: <METADATA> then <TSV_DATA>; only the table inside is read, never the metadata.
        tsvData(text)?.let { inner ->
            return if (inner.isBlank()) mapper.createObjectNode().set<JsonNode>("logs", mapper.createArrayNode()) else parseTable(inner)
        }
        val candidates = buildList {
            add(text.trim())
            Regex("```(?:json|yaml|yml)?\\s*\\n(.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(text).forEach { add(it.groupValues[1].trim()) }
        }
        for (candidate in candidates) {
            runCatching { mapper.readTree(candidate) }.getOrNull()?.takeIf { it.isContainerNode }?.let { return it }
        }
        for (candidate in candidates) {
            val loaded = runCatching { Yaml().load<Any?>(candidate) }.getOrNull()
            if (loaded is Map<*, *> || loaded is List<*>) return mapper.valueToTree(loaded)
        }
        return parseTable(text)
    }

    /** The inner content of the `<TSV_DATA>` block, `null` when the text has none. */
    private fun tsvData(text: String): String? =
        Regex("<TSV_DATA>(.*?)</TSV_DATA>", RegexOption.DOT_MATCHES_ALL).find(text)?.groupValues?.get(1)

    /** A header row (tab, `|` or comma separated) naming at least a timestamp or a message column. */
    private fun parseTable(text: String): JsonNode? {
        val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() && !it.matches(Regex("^[|\\-:\\s]+$")) }
        val headerIndex = lines.indexOfFirst { line ->
            val lower = line.lowercase()
            ("timestamp" in lower || "message" in lower) && (line.contains('\t') || line.contains('|') || line.contains(','))
        }
        if (headerIndex < 0) return null
        val header = lines[headerIndex]
        val separator = when {
            header.contains('\t') -> "\t"
            header.contains('|') -> "|"
            else -> ","
        }
        fun cells(line: String) = line.split(separator).map { it.trim() }.let { if (separator == "|") it.filterIndexed { i, c -> !(c.isEmpty() && (i == 0 || i == it.lastIndex)) } else it }
        val columns = cells(header).map { it.lowercase() }
        val rows = mapper.createArrayNode()
        lines.drop(headerIndex + 1).forEach { line ->
            val values = cells(line)
            if (values.size < 2) return@forEach
            val row = mapper.createObjectNode()
            columns.forEachIndexed { i, column ->
                // The message may contain the separator: the last column takes the rest.
                val value = if (i == columns.lastIndex) values.drop(i).joinToString(separator) else values.getOrNull(i)
                value?.let { row.put(column, it) }
            }
            rows.add(row)
        }
        return mapper.createObjectNode().set<JsonNode>("logs", rows)
    }

    internal fun findDashboard(tree: JsonNode?): JsonNode? =
        tree?.let { root -> breadthFirst(root).firstOrNull { it.isObject && it.path("widgets").isArray } }

    /** The first array of log-looking objects anywhere in [tree], as events; `null` when there is none. */
    internal fun parseLogs(tree: JsonNode?): List<LogEvent>? {
        tree ?: return null
        val list = breadthFirst(tree).firstOrNull { node ->
            node.isArray && node.size() > 0 && node.all { it.isObject } && node.any(::looksLikeLog)
        } ?: breadthFirst(tree).firstOrNull { node ->
            node.isArray && node.size() == 0 && listOf("data", "logs", "events", "results").any { tree.has(it) }
        }
        return list?.mapNotNull(::toEvent)
    }

    private fun looksLikeLog(node: JsonNode) =
        listOf("message", "attributes", "timestamp", "content", "msg", "date").any { node.has(it) }

    private fun toEvent(node: JsonNode): LogEvent? {
        if (node.path("attributes").path("timestamp").isTextual) {
            return runCatching { HttpDatadogClient.parseEvent(node) }.getOrNull()
        }
        val content = if (node.path("content").isObject) node.path("content") else node
        val attrs = content.path("attributes").takeIf { it.isObject } ?: content
        fun field(vararg names: String): String? = names.firstNotNullOfOrNull { name -> text(content, name) ?: text(attrs, name) ?: text(node, name) }
        val timestamp = field("timestamp", "date", "time", "@timestamp")?.let(::parseInstant) ?: return null
        return LogEvent(
            id = field("id", "log_id", "_id") ?: text(node, "id"),
            timestamp = timestamp,
            service = field("service"),
            status = field("status", "level", "severity"),
            host = field("host", "hostname"),
            message = field("message", "msg", "error.message") ?: "",
            errorKind = field("error.kind", "error.type"),
            errorMessage = field("error.message"),
            errorStack = field("error.stack"),
            issueId = field("issue.id"),
        )
    }

    /** `a.b` as a nested path or as a flat key. */
    private fun text(node: JsonNode, name: String): String? {
        val flat = node.get(name)
        if (flat != null && !flat.isContainerNode && !flat.isNull) return flat.asText().takeIf { it.isNotBlank() }
        if ('.' !in name) return null
        val nested = name.split('.').fold(node as JsonNode?) { acc, part -> acc?.get(part) }
        return nested?.takeIf { !it.isContainerNode && !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
    }

    internal fun parseInstant(value: String): Instant? {
        val v = value.trim()
        v.toLongOrNull()?.let { n -> return if (n > 100_000_000_000L) Instant.ofEpochMilli(n) else Instant.ofEpochSecond(n) }
        runCatching { return Instant.parse(v) }
        runCatching { return java.time.OffsetDateTime.parse(v).toInstant() }
        for (pattern in listOf("yyyy-MM-dd HH:mm:ss.SSS", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss.SSS", "yyyy-MM-dd'T'HH:mm:ss")) {
            runCatching { return LocalDateTime.parse(v.removeSuffix(" UTC").removeSuffix("Z"), DateTimeFormatter.ofPattern(pattern)).toInstant(ZoneOffset.UTC) }
        }
        return null
    }

    private fun nextCursor(tree: JsonNode): String? =
        listOf(
            tree.path("meta").path("page").path("after"),
            tree.path("next_cursor"),
            tree.path("nextCursor"),
            tree.path("cursor"),
            tree.path("page").path("after"),
        ).firstOrNull { it.isTextual && it.asText().isNotBlank() }?.asText()

    private fun looksEmpty(text: String): Boolean {
        val lower = text.lowercase()
        return text.isBlank() ||
            listOf("no logs", "no results", "0 logs", "no matching", "not found any").any { it in lower } ||
            Regex("<(count|displayed_items)>\\s*0\\s*</\\1>").containsMatchIn(lower)
    }

    private fun breadthFirst(root: JsonNode): Sequence<JsonNode> = sequence {
        val queue = ArrayDeque<JsonNode>().apply { add(root) }
        var seen = 0
        while (queue.isNotEmpty() && seen < 10_000) {
            val node = queue.removeFirst()
            seen++
            yield(node)
            if (node.isContainerNode) node.forEach { queue.add(it) }
        }
    }
}
