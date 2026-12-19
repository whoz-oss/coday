package io.whozoss.durable.web

import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.pipeline.ActivityService
import io.whozoss.durable.pipeline.DigestSend
import io.whozoss.durable.pipeline.SweepService
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class RunSweepRequest(val watchId: String)
data class PullRequestReport(val ticket: String, val url: String, val number: Int? = null, val summary: String? = null)

/**
 * The sweep-facing API, exposed to AgentOS as an HTTP_API integration (CODAY_DURABLE) whose contract is
 * `openapi/durable-agent-http-api.yaml`, served at [ApiTokenFilter.OPENAPI_PATH]. Three operations:
 * `run_log_sweep` (triggered by the LOOP agent Durablay, no LLM, one call per scheduled run), `record_pull_request`
 * (called by Factory once the PR of a ticket is open) and `send_activity_digest` (a weekly ScheduledPrompt on Durablay).
 * The sweep performs and closes everything itself.
 */
@RestController
@RequestMapping("/api/durable/agent")
class AgentController(private val sweepService: SweepService, private val activity: ActivityService) {
    /** The weekly activity digest, at most once per week; answers sent = false with the reason while no Slack channel is configured. */
    @PostMapping("/activity-digest")
    fun activityDigest(): DigestSend = activity.sendWeeklyDigest()

    @PostMapping("/sweeps")
    fun runSweep(@RequestBody request: RunSweepRequest): AgentSweepRun =
        AgentSweepRun.of(sweepService.run(request.watchId, SweepTrigger.AGENT))

    @PostMapping("/pull-requests")
    fun pullRequest(@RequestBody report: PullRequestReport): AgentIncidentAck {
        require(JIRA_KEY.matches(report.ticket)) { "ticket must look like ABC-123" }
        val match = requireNotNull(PR_URL.matchEntire(report.url.trim())) { "url must be a GitHub pull request URL" }
        val number = report.number ?: match.groupValues[1].toInt()
        val summary = report.summary?.trim()?.takeIf { it.isNotEmpty() }?.take(SUMMARY_MAX)
        return AgentIncidentAck.of(sweepService.recordPullRequestForTicket(report.ticket, report.url.trim(), number, summary))
    }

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
