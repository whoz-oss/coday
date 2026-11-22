package io.whozoss.durable.web

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.agentos.AgentOsAgentOption
import io.whozoss.durable.agentos.AgentOsDirectory
import io.whozoss.durable.agentos.AgentOsNamespaceOption
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.factory.FactoryScopes
import io.whozoss.durable.factory.FactoryWorkflowOption
import io.whozoss.durable.factory.FactoryWorkflows
import io.whozoss.durable.factory.FactoryWorkstream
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
    /** The read-only GitHub integration the GitHub sources read through (issues, Actions runs). */
    val githubIntegration: String,
    /** AgentOS's view: one entry per integration coday-durable is granted (status, canAuthorize…). */
    val connections: JsonNode,
)

data class AuthorizeInput(val namespaceId: String)

data class ProbeInput(val namespaceId: String, val tool: String, val payload: Map<String, Any?> = emptyMap())

/**
 * Names for the cockpit's pickers: the AgentOS namespaces the caller can read, and the agents of one, so that nobody has to
 * copy a UUID. AgentOS being unreachable gives empty lists, never an error: the forms then keep a text field.
 */
@RestController
@RequestMapping("/api/durable/agentos")
class AgentOsDirectoryController(private val directory: AgentOsDirectory) {
    @GetMapping("/namespaces")
    fun namespaces(http: HttpServletRequest): List<AgentOsNamespaceOption> = directory.namespaces(http.callerIdentity())

    @GetMapping("/agents")
    fun agents(@RequestParam namespaceId: String, http: HttpServletRequest): List<AgentOsAgentOption> =
        directory.agents(namespaceId, http.callerIdentity())
}

/**
 * Names for the watch form's workflow type picker: the workflow definitions registered in Factory (one entry per type and version).
 * Factory being unreachable gives an empty list, never an error: the form then keeps a text field.
 */
@RestController
@RequestMapping("/api/durable/factory")
class FactoryDirectoryController(private val factory: FactoryWorkflows, private val scopes: FactoryScopes) {
    @GetMapping("/workflow-types")
    fun workflowTypes(): List<FactoryWorkflowOption> = factory.definitions()

    /**
     * The Factory workstreams the caller may read (active ones whose namespace the server lets the caller use), for the optional workstream filter of a
     * Factory executions watch. Empty when Factory or the authorization cannot be read, or the caller is not identified: the form then keeps a text field.
     */
    @GetMapping("/workstreams")
    fun workstreams(http: HttpServletRequest): List<FactoryWorkstream> = scopes.readableBy(http.callerIdentity())
}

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
            jiraIntegration = properties.jira.integrationName,
            githubIntegration = properties.github.integrationName,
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
