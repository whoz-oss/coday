package io.whozoss.durable.web

import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.pipeline.SweepService
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class RunSweepRequest(val watchId: String)
data class TicketReport(val jiraKey: String)
data class WorkflowReport(val workflowId: String)
data class SkipReport(val kind: ActionKind, val reason: String)
data class CompleteRequest(val note: String? = null)
data class PullRequestReport(val ticket: String, val url: String, val number: Int? = null, val summary: String? = null)

/**
 * The agent-facing API, exposed to AgentOS as an HTTP_API integration (CODAY_DURABLE) whose
 * contract is `openapi/durable-agent-http-api.yaml`, served at [ApiTokenFilter.OPENAPI_PATH].
 *
 * Bind it to the coday-durable agent with a tool allowlist of exactly these operations: the
 * scheduled run is unattended, so the agent must be the simple agent (no confirmation prompts).
 */
@RestController
@RequestMapping("/api/durable/agent")
class AgentController(private val sweepService: SweepService) {
    @PostMapping("/sweeps")
    fun runSweep(@RequestBody request: RunSweepRequest): AgentSweepRun =
        AgentSweepRun.of(sweepService.run(request.watchId, SweepTrigger.AGENT))

    @PostMapping("/incidents/{id}/ticket")
    fun ticket(@PathVariable id: String, @RequestBody report: TicketReport): AgentIncidentAck {
        require(JIRA_KEY.matches(report.jiraKey)) { "jiraKey must look like ABC-123" }
        return AgentIncidentAck.of(sweepService.recordTicket(id, report.jiraKey))
    }

    @PostMapping("/incidents/{id}/workflow")
    fun workflow(@PathVariable id: String, @RequestBody report: WorkflowReport): AgentIncidentAck {
        require(report.workflowId.isNotBlank() && report.workflowId.length <= 128) { "workflowId is required" }
        return AgentIncidentAck.of(sweepService.recordWorkflow(id, report.workflowId))
    }

    @PostMapping("/incidents/{id}/skip")
    fun skip(@PathVariable id: String, @RequestBody report: SkipReport): Map<String, String> {
        require(report.reason.isNotBlank()) { "reason is required" }
        sweepService.skipAction(id, report.kind, report.reason.take(500))
        return mapOf("incidentId" to id, "skipped" to report.kind.name)
    }

    @PostMapping("/pull-requests")
    fun pullRequest(@RequestBody report: PullRequestReport): AgentIncidentAck {
        require(JIRA_KEY.matches(report.ticket)) { "ticket must look like ABC-123" }
        val match = requireNotNull(PR_URL.matchEntire(report.url.trim())) { "url must be a GitHub pull request URL" }
        val number = report.number ?: match.groupValues[1].toInt()
        val summary = report.summary?.trim()?.takeIf { it.isNotEmpty() }?.take(SUMMARY_MAX)
        return AgentIncidentAck.of(sweepService.recordPullRequestForTicket(report.ticket, report.url.trim(), number, summary))
    }

    @PostMapping("/sweeps/{id}/complete")
    fun complete(@PathVariable id: String, @RequestBody(required = false) request: CompleteRequest?): AgentSweepAck =
        AgentSweepAck.of(sweepService.complete(id, request?.note?.take(500)))

    companion object {
        private val JIRA_KEY = Regex("^[A-Z][A-Z0-9_]+-\\d+$")
        private val PR_URL = Regex("^https://github\\.com/[\\w.-]+/[\\w.-]+/pull/(\\d+)/?$")
        private const val SUMMARY_MAX = 1000
    }
}

/** The HTTP_API contract, unauthenticated so AgentOS can fetch it as `spec.url`. */
@RestController
class AgentContractController {
    @GetMapping(ApiTokenFilter.OPENAPI_PATH, produces = ["application/yaml"])
    fun contract(): ResponseEntity<ByteArray> = ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/yaml"))
        .body(ClassPathResource("openapi/durable-agent-http-api.yaml").inputStream.use { it.readBytes() })
}
