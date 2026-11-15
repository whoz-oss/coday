package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.WatchSource

/** What a dashboard offers as log sources (for the cockpit's "inspect dashboard" step). */
data class DashboardInspection(
    val dashboardId: String,
    val title: String,
    val url: String?,
    val sources: List<WatchSource>,
    /** Widgets without a log query (metrics, notes…), listed so the user sees why they are absent. */
    val ignoredWidgets: List<String>,
)

/**
 * Extracts the log queries of a Datadog dashboard definition (API v1 `GET /dashboard/{id}`).
 *
 * Supported shapes: the legacy `log_query.search.query`, formula queries
 * (`queries[].data_source == logs`, `search.query`), list streams (`query.query_string` with a
 * logs data source), the `log_stream` widget (`definition.query`) and nested `group` /
 * `powerpack` widgets. Template variables (`$env`) are replaced by `prefix:default`, or removed
 * when their default is `*`.
 */
object DashboardParser {
    private val LOG_STREAM_SOURCES = setOf("logs_stream", "logs_pattern_stream", "logs_transaction_stream")

    fun parse(dashboard: JsonNode): DashboardInspection {
        val variables = templateVariables(dashboard)
        val sources = mutableListOf<WatchSource>()
        val ignored = mutableListOf<String>()
        dashboard.path("widgets").forEach { collect(it, variables, sources, ignored) }
        return DashboardInspection(
            dashboardId = dashboard.path("id").asText(),
            title = dashboard.path("title").asText(""),
            url = dashboard.path("url").textValue(),
            sources = sources.distinctBy { it.query },
            ignoredWidgets = ignored,
        )
    }

    private fun collect(
        widget: JsonNode,
        variables: Map<String, String>,
        sources: MutableList<WatchSource>,
        ignored: MutableList<String>,
    ) {
        val definition = widget.path("definition")
        val widgetId = widget.path("id").asText()
        val type = definition.path("type").asText()
        val title = definition.path("title").asText("").ifBlank { "$type $widgetId" }

        if (definition.has("widgets")) {
            definition.path("widgets").forEach { collect(it, variables, sources, ignored) }
            return
        }

        val queries = buildList {
            if (type == "log_stream") definition.path("query").textValue()?.let { add(it) }
            requestsOf(definition).forEach { request ->
                request.path("log_query").path("search").path("query").textValue()?.let { add(it) }
                request.path("queries").forEach { q ->
                    if (q.path("data_source").asText() == "logs") q.path("search").path("query").textValue()?.let { add(it) }
                }
                val streamQuery = request.path("query")
                if (streamQuery.path("data_source").asText() in LOG_STREAM_SOURCES) {
                    streamQuery.path("query_string").textValue()?.let { add(it) }
                }
            }
        }

        if (queries.isEmpty()) {
            ignored += title
            return
        }
        queries.map { resolve(it, variables) }.distinct().forEachIndexed { index, query ->
            sources += WatchSource(
                id = if (index == 0) widgetId else "$widgetId-$index",
                kind = SourceKind.DATADOG_LOGS,
                title = if (queries.size > 1) "$title #${index + 1}" else title,
                query = query.ifBlank { "*" },
                config = mapOf("widgetId" to widgetId),
            )
        }
    }

    /** `requests` is a list for most widgets, an object of named requests for a few (scatterplot). */
    private fun requestsOf(definition: JsonNode): List<JsonNode> {
        val requests = definition.path("requests")
        return when {
            requests.isArray -> requests.toList()
            requests.isObject -> requests.properties().map { it.value }
            else -> emptyList()
        }
    }

    private fun templateVariables(dashboard: JsonNode): Map<String, String> =
        dashboard.path("template_variables").associate { variable ->
            val name = variable.path("name").asText()
            val prefix = variable.path("prefix").textValue()
            val default = variable.path("defaults").firstOrNull()?.asText()
                ?: variable.path("default").textValue()
                ?: "*"
            name to when {
                default == "*" -> ""
                prefix.isNullOrBlank() -> default
                else -> "$prefix:$default"
            }
        }

    private fun resolve(query: String, variables: Map<String, String>): String {
        var resolved = query
        // Longest names first so `$env_name` is not eaten by `$env`.
        variables.keys.sortedByDescending { it.length }.forEach { name ->
            resolved = resolved.replace(Regex("\\$${Regex.escape(name)}(\\.value)?\\b"), variables.getValue(name))
        }
        return resolved.replace(Regex("\\s+"), " ").trim()
    }
}
