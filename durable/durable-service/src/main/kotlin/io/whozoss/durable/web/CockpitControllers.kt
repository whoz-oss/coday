package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.datadog.DashboardInspection
import io.whozoss.durable.datadog.DatadogAccess
import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.pipeline.NotFoundException
import io.whozoss.durable.pipeline.SweepService
import io.whozoss.durable.pipeline.WatchInput
import io.whozoss.durable.pipeline.WatchService
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.JudgeLedger
import io.whozoss.durable.store.SweepRepository
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.ZoneOffset

/**
 * Module manifest: what the future Coday module toggle (and the cockpit) need to know about
 * coday-durable — identity, version, which integrations are configured, what it depends on.
 */
@RestController
@RequestMapping("/api/durable/module")
class ModuleController(private val properties: DurableProperties) {
    @GetMapping
    fun manifest(): Map<String, Any?> = mapOf(
        "id" to "coday-durable",
        "name" to "coday-durable",
        "version" to (javaClass.`package`.implementationVersion ?: "dev"),
        "status" to "up",
        "cockpitPath" to "/durable/",
        "agentApi" to ApiTokenFilter.OPENAPI_PATH,
        "configured" to mapOf(
            "datadog" to (properties.datadog.configured || !properties.datadog.useApi),
            "datadogMode" to (if (properties.datadog.useApi) "api" else "agentos"),
            "judge" to properties.judge.configured,
            "slack" to properties.slack.configured,
            "agentConfig" to properties.agentos.agentConfigId.isNotBlank(),
        ),
        "dependencies" to mapOf(
            "agentos" to mapOf(
                "url" to properties.agentos.url,
                "requires" to "ScheduledPrompt interval unit MINUTE",
            ),
            "factory" to mapOf("url" to properties.factory.url, "optional" to true),
        ),
    )
}

/** [namespaceId]: whose Datadog connection to read it with, when Datadog goes through AgentOS. */
data class InspectRequest(val dashboard: String, val namespaceId: String = "")

data class PullRequestInput(val url: String, val number: Int? = null)

@RestController
@RequestMapping("/api/durable")
class WatchController(
    private val watchService: WatchService,
    private val sweepService: SweepService,
    private val sweeps: SweepRepository,
    private val incidents: IncidentRepository,
    private val ledger: JudgeLedger,
    private val clock: Clock,
) {
    @PostMapping("/datadog/inspect")
    fun inspect(@RequestBody request: InspectRequest, http: HttpServletRequest): DashboardInspection =
        watchService.inspect(request.dashboard, DatadogAccess(request.namespaceId, http.callerIdentity()))

    @GetMapping("/watches")
    fun list(): List<WatchSummary> = watchService.list().map(::summary)

    @PostMapping("/watches")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestBody input: WatchInput, request: HttpServletRequest): Watch =
        watchService.create(input, request.callerIdentity())

    @GetMapping("/watches/{id}")
    fun get(@PathVariable id: String): WatchSummary = summary(watchService.get(id))

    @PutMapping("/watches/{id}")
    fun update(@PathVariable id: String, @RequestBody input: WatchInput): Watch = watchService.update(id, input)

    @DeleteMapping("/watches/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(@PathVariable id: String) = watchService.delete(id)

    @PostMapping("/watches/{id}/start")
    fun start(@PathVariable id: String): Watch = watchService.start(id)

    @PostMapping("/watches/{id}/stop")
    fun stop(@PathVariable id: String): Watch = watchService.stop(id)

    @PostMapping("/watches/{id}/refresh-sources")
    fun refreshSources(@PathVariable id: String): Watch = watchService.refreshSources(id)

    /** "Analyse now" from the cockpit: a manual sweep, which closes itself when no action is required. */
    @PostMapping("/watches/{id}/sweeps")
    fun sweepNow(@PathVariable id: String): SweepView = sweepService.run(id, SweepTrigger.MANUAL).sweep.let { SweepView(it, it.audit) }

    @GetMapping("/watches/{id}/sweeps")
    fun sweepsOf(@PathVariable id: String, @RequestParam(defaultValue = "50") limit: Int): List<SweepView> =
        sweeps.findByWatch(id, limit.coerceIn(1, 200)).map { SweepView(it, it.audit) }

    @GetMapping("/watches/{id}/incidents")
    fun incidentsOf(
        @PathVariable id: String,
        @RequestParam(required = false) status: List<IncidentStatus>?,
        @RequestParam(required = false) category: List<IncidentCategory>?,
        @RequestParam(required = false) criticalOnly: Boolean?,
    ): List<Incident> = incidents.findByWatch(id, status?.toSet())
        .filter { category == null || it.category in category }
        .filter { criticalOnly != true || it.critical }
        .sortedWith(compareByDescending<Incident> { it.status.open }.thenByDescending { it.impact })

    @GetMapping("/watches/{id}/categories")
    fun categories(@PathVariable id: String): CategoryBreakdown {
        val all = incidents.findByWatch(id)
        return CategoryBreakdown(
            byCategory = all.groupingBy { it.category.name }.eachCount(),
            byStatus = all.groupingBy { it.status.name }.eachCount(),
            byService = all.groupingBy { it.service ?: "?" }.eachCount().entries.sortedByDescending { it.value }.take(20)
                .associate { it.key to it.value },
            critical = all.count { it.critical },
            total = all.size,
        )
    }

    @GetMapping("/sweeps/{id}")
    fun sweep(@PathVariable id: String): SweepView {
        val sweep = sweeps.findById(id) ?: throw NotFoundException("Sweep $id not found")
        return SweepView(sweep, sweep.audit, ledger.findBySweep(id))
    }

    @GetMapping("/incidents/{id}")
    fun incident(@PathVariable id: String): Incident = incidents.findById(id) ?: throw NotFoundException("Incident $id not found")

    @PostMapping("/incidents/{id}/mute")
    fun mute(@PathVariable id: String): Incident = transition(id, IncidentStatus.MUTED, "muted from the cockpit")

    @PostMapping("/incidents/{id}/reopen")
    fun reopen(@PathVariable id: String): Incident = transition(id, IncidentStatus.DETECTED, "reopened from the cockpit")

    @PostMapping("/incidents/{id}/resolve")
    fun resolve(@PathVariable id: String): Incident = transition(id, IncidentStatus.RESOLVED, "resolved from the cockpit")

    @PostMapping("/incidents/{id}/pull-request")
    fun pullRequest(@PathVariable id: String, @RequestBody input: PullRequestInput): Incident =
        sweepService.recordPullRequest(id, input.url, input.number)

    private fun transition(id: String, status: IncidentStatus, note: String): Incident {
        val incident = incidents.findById(id) ?: throw NotFoundException("Incident $id not found")
        return incidents.save(incident.withStatus(status, clock.instant(), note))
    }

    private fun summary(watch: Watch): WatchSummary {
        val all = incidents.findByWatch(watch.id)
        val last = sweeps.findByWatch(watch.id, 1).firstOrNull()
        val startOfDay = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
        val today = sweeps.findByWatch(watch.id, 200).filter { it.createdAt >= startOfDay }
        return WatchSummary(
            watch = watch,
            openIncidents = all.count { it.status.open },
            criticalOpen = all.count { it.status.open && it.critical },
            lastSweep = last?.let { SweepView(it, it.audit) },
            costTodayUsd = today.sumOf { it.cost.judgeUsd },
        )
    }
}
