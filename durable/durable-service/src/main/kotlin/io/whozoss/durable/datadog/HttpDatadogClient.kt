package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.config.DurableProperties
import org.springframework.http.MediaType
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriUtils
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant

/**
 * Datadog REST client (API v1 dashboards, API v2 logs search) authenticated with the
 * `DD-API-KEY` / `DD-APPLICATION-KEY` pair held by coday-durable itself.
 */
@Component
class HttpDatadogClient(
    properties: DurableProperties,
    private val mapper: ObjectMapper,
) : DatadogClient {
    private val props = properties.datadog

    private val rest: RestClient by lazy {
        val factory = SimpleClientHttpRequestFactory().apply {
            setConnectTimeout(Duration.ofSeconds(props.timeoutSeconds))
            setReadTimeout(Duration.ofSeconds(props.timeoutSeconds))
        }
        RestClient.builder()
            .requestFactory(factory)
            .baseUrl("https://api.${props.site}")
            .defaultHeader("DD-API-KEY", props.apiKey)
            .defaultHeader("DD-APPLICATION-KEY", props.appKey)
            .build()
    }

    private fun requireConfigured() {
        check(props.configured) { "Datadog is not configured (DURABLE_DATADOG_API_KEY / DURABLE_DATADOG_APP_KEY)" }
    }

    override fun getDashboard(dashboardId: String): JsonNode {
        requireConfigured()
        return rest.get().uri("/api/v1/dashboard/{id}", dashboardId).retrieve().body(JsonNode::class.java)
            ?: error("Empty dashboard response for $dashboardId")
    }

    override fun searchLogs(query: String, from: Instant, to: Instant, maxEvents: Int): LogPage {
        requireConfigured()
        val events = mutableListOf<LogEvent>()
        var cursor: String? = null
        do {
            val body = mapper.createObjectNode().apply {
                putObject("filter").put("query", query).put("from", from.toString()).put("to", to.toString())
                put("sort", "timestamp")
                putObject("page").apply {
                    put("limit", minOf(PAGE_SIZE, maxEvents - events.size))
                    cursor?.let { put("cursor", it) }
                }
            }
            val page = rest.post().uri("/api/v2/logs/events/search")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(JsonNode::class.java) ?: break
            page.path("data").forEach { events += parseEvent(it) }
            cursor = page.path("meta").path("page").path("after").textValue()
        } while (cursor != null && events.size < maxEvents)
        return LogPage(events = events, truncated = cursor != null)
    }

    override fun logExplorerUrl(query: String, from: Instant, to: Instant): String =
        "https://${appHost()}/logs?query=${UriUtils.encodeQueryParam(query, StandardCharsets.UTF_8)}" +
            "&from_ts=${from.toEpochMilli()}&to_ts=${to.toEpochMilli()}&live=false"

    override fun dashboardUrl(dashboardId: String): String = "https://${appHost()}/dashboard/$dashboardId"

    /** US1 and EU use `app.<site>`; the other sites (us3, us5, ap1…) serve the app on the site host itself. */
    private fun appHost(): String =
        if (props.site == "datadoghq.com" || props.site == "datadoghq.eu") "app.${props.site}" else props.site

    companion object {
        private const val PAGE_SIZE = 1000

        fun parseEvent(node: JsonNode): LogEvent {
            val attrs = node.path("attributes")
            val custom = attrs.path("attributes")
            val error = custom.path("error")
            return LogEvent(
                id = node.path("id").textValue(),
                timestamp = attrs.path("timestamp").textValue()?.let(Instant::parse) ?: Instant.EPOCH,
                service = attrs.path("service").textValue(),
                status = attrs.path("status").textValue(),
                host = attrs.path("host").textValue(),
                message = attrs.path("message").textValue() ?: error.path("message").textValue() ?: "",
                errorKind = error.path("kind").textValue() ?: error.path("type").textValue(),
                errorMessage = error.path("message").textValue(),
                errorStack = error.path("stack").textValue(),
                issueId = custom.path("issue").path("id").textValue(),
            )
        }
    }
}
