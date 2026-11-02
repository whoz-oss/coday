package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.JsonNode
import java.time.Instant

/** One log event as returned by the Logs Search API, reduced to what the pipeline uses. */
data class LogEvent(
    val id: String?,
    val timestamp: Instant,
    val service: String?,
    val status: String?,
    val host: String?,
    val message: String,
    val errorKind: String? = null,
    val errorMessage: String? = null,
    val errorStack: String? = null,
    /** Error Tracking issue id, when the event belongs to one: the best possible fingerprint. */
    val issueId: String? = null,
)

data class LogPage(val events: List<LogEvent>, val truncated: Boolean)

/**
 * For whom Datadog is read: the watch's namespace and owner. Ignored with coday-durable's own API keys;
 * through AgentOS it selects the user whose Datadog connection (stored OAuth token) is used.
 */
data class DatadogAccess(val namespaceId: String, val owner: String?)

/** Read-only Datadog access: dashboards and log search. */
interface DatadogClient {
    /** The dashboard definition, API v1 shape (`title`, `widgets`, `template_variables`). */
    fun getDashboard(dashboardId: String, access: DatadogAccess): JsonNode

    /** Every event matching [query] in `[from, to)`, oldest first, at most [maxEvents]. */
    fun searchLogs(query: String, from: Instant, to: Instant, maxEvents: Int, access: DatadogAccess): LogPage

    /** Log Explorer deep link for a query and window. */
    fun logExplorerUrl(query: String, from: Instant, to: Instant): String

    fun dashboardUrl(dashboardId: String): String
}
