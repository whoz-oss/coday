package io.whozoss.durable.web

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class ConnectionsView(
    val namespaceId: String,
    /** `api` (coday-durable's own keys) or `agentos` (the Datadog connection below). */
    val datadogMode: String,
    val datadogIntegration: String,
    val jiraIntegration: String,
    /** AgentOS's view: one entry per integration coday-durable is granted (status, canAuthorize…). */
    val connections: JsonNode,
)

data class AuthorizeInput(val namespaceId: String)

data class ProbeInput(val namespaceId: String, val tool: String, val payload: Map<String, Any?> = emptyMap())

/**
 * The cockpit's Connections page: Datadog and Jira are connected once per user through AgentOS (OAuth,
 * stored and refreshed by AgentOS), then every sweep and ticket reuses that connection.
 * `probe` runs one granted tool and returns its raw answer, to see what the MCP server sends back.
 */
@RestController
@RequestMapping("/api/durable/connections")
class ConnectionController(
    private val properties: DurableProperties,
    private val connections: AppConnections,
    private val tools: AppTools,
) {
    @GetMapping
    fun list(@RequestParam namespaceId: String, http: HttpServletRequest): ConnectionsView =
        ConnectionsView(
            namespaceId = namespaceId,
            datadogMode = if (properties.datadog.useApi) "api" else "agentos",
            datadogIntegration = properties.datadog.integration,
            jiraIntegration = properties.jira.integration,
            connections = connections.list(namespaceId, http.callerIdentity()),
        )

    @PostMapping("/{integration}/authorize")
    fun authorize(@PathVariable integration: String, @RequestBody input: AuthorizeInput, http: HttpServletRequest): JsonNode =
        connections.authorize(input.namespaceId, http.callerIdentity(), integration)

    @GetMapping("/{integration}/tools")
    fun tools(@PathVariable integration: String, @RequestParam namespaceId: String, http: HttpServletRequest): JsonNode =
        connections.tools(namespaceId, http.callerIdentity(), integration)

    @PostMapping("/probe")
    fun probe(@RequestBody input: ProbeInput, http: HttpServletRequest): AppToolResult =
        tools.call(input.namespaceId, http.callerIdentity(), input.tool, input.payload)
}
