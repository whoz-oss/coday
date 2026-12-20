package io.whozoss.durable.web

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.datadog.DashboardInspection
import io.whozoss.durable.datadog.DatadogAccess
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.NotFoundException
import io.whozoss.durable.pipeline.RunSequencingService
import io.whozoss.durable.pipeline.SequencingAck
import io.whozoss.durable.pipeline.SupervisorFeedView
import io.whozoss.durable.pipeline.SupervisorMessageResult
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.pipeline.SourceOption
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
class ModuleController(private val properties: DurableProperties, private val settings: DurableSettingsService) {
    @GetMapping
    fun manifest(): Map<String, Any?> = settings.current().let { configured -> mapOf(
        "id" to "coday-durable",
        "name" to "coday-durable",
        "version" to (javaClass.`package`.implementationVersion ?: "dev"),
        "status" to "up",
        "cockpitPath" to "/durable/",
        "agentApi" to ApiTokenFilter.OPENAPI_PATH,
        "configured" to mapOf(
            "datadog" to true,
            "datadogMode" to "agentos",
            "judge" to (configured.judgeIntegration.isNotBlank() && configured.judgeModel.isNotBlank()),
            "slack" to configured.slackIntegration.isNotBlank(),
            "agentConfig" to configured.schedulerAgentConfigId.isNotBlank(),
        ),
        "dependencies" to mapOf(
            "agentos" to mapOf(
                "url" to properties.agentos.url,
                "requires" to "ScheduledPrompt interval unit MINUTE",
            ),
            "factory" to mapOf("url" to properties.factory.url, "optional" to true),
        ),
    ) }
}

/** [namespaceId]: whose Datadog connection to read it with, when Datadog goes through AgentOS. */
data class InspectRequest(val dashboard: String, val namespaceId: String = "")

/**
 * Generic inspect: [url] is what was pasted (a Datadog dashboard URL or id, a Jira filter / dashboard URL or a JQL),
 * [kind] which adapter reads it (null = detected from the url), [namespaceId] whose connection to read it with.
 */
data class GenericInspectRequest(val kind: SourceKind? = null, val url: String = "", val namespaceId: String = "")

/** What is being typed in the watch form, to detect its kind while typing. */
data class DetectRequest(val url: String = "")

/** The kind recognised for a pasted text, with its label; both null when nothing recognises it. */
data class DetectView(val kind: SourceKind?, val label: String?)

/** A source kind that can be swept, with what the watch form needs to show for it. */
data class SourceKindView(
    val kind: SourceKind,
    val label: String,
    val profile: TriageProfile,
    /** What to paste in the inspect field. */
    val inspectHint: String,
    /** Per-source options (stored in `WatchSource.config`). */
    val options: List<SourceOption>,
    /** Sample pastes of the kind. */
    val examples: List<String>,
    /** Fields of `WatchInput.actions` that make sense for this kind (dotted paths, e.g. `ticketTransitions.onStart`). */
    val actionFields: List<String>,
    /** The modes the kind supports (GitHub Actions is ALERT only, GitHub issues ALERT or FIX: the others are refused with a reason). */
    val modes: List<WatchMode>,
    /** Why the other modes are refused; null when every mode is supported. */
    val modesNote: String?,
)

data class PullRequestInput(val url: String, val number: Int? = null)

/** [whenBusy]: `follow-up` (default) queues the message behind the agent's current turn, `interrupt` stops that turn first. [answerToEventId]: optional `QuestionEvent.id` being answered. */
data class SupervisorMessageInput(
    val watchId: String? = null,
    val content: String = "",
    val whenBusy: String? = null,
    val answerToEventId: String? = null,
)

data class SupervisorAnswerInput(val choice: String = "")

data class SupervisorModelInput(val watchId: String? = null, val modelName: String = "")

data class SupervisorConfigChangeApplyInput(
    val watchId: String? = null,
    val expectedPlanHash: String = "",
    val secrets: Map<String, String> = emptyMap(),
)

data class SupervisorConfigChangeRejectInput(
    val watchId: String? = null,
    val comment: String? = null,
)

/** [waitFor]: ids, Jira keys or `#42` of the items that must merge first; empty releases the item. */
data class SequenceInput(val waitFor: List<String> = emptyList(), val reason: String? = null)

/** The Agent drawer of the cockpit: what the supervisor did and asks, and what the user tells it. */
@RestController
@RequestMapping("/api/durable")
class SupervisorController(private val supervisor: RunSequencingService) {
    @GetMapping("/supervisor")
    fun feed(@RequestParam(required = false) watchId: String?, http: HttpServletRequest): SupervisorFeedView =
        supervisor.feed(watchId, http.callerIdentity())

    @PostMapping("/supervisor/messages")
    fun message(@RequestBody input: SupervisorMessageInput, http: HttpServletRequest): SupervisorMessageResult =
        supervisor.message(input.watchId, input.content, input.whenBusy, http.callerIdentity(), input.answerToEventId)

    @PostMapping("/supervisor/model")
    fun updateModel(@RequestBody input: SupervisorModelInput, http: HttpServletRequest): Map<String, String> =
        mapOf("modelName" to supervisor.updateModel(input.watchId, input.modelName, http.callerIdentity()))

    @PostMapping("/supervisor/questions/{incidentId}/answer")
    fun answer(@PathVariable incidentId: String, @RequestBody input: SupervisorAnswerInput): SequencingAck =
        supervisor.answer(incidentId, input.choice)

    @PostMapping("/supervisor/config-changes/{questionId}/apply")
    fun applyConfigChange(
        @PathVariable questionId: String,
        @RequestBody input: SupervisorConfigChangeApplyInput,
        http: HttpServletRequest,
    ): JsonNode = supervisor.applyConfigChange(input.watchId, questionId, input.expectedPlanHash, input.secrets, http.callerIdentity())

    @PostMapping("/supervisor/config-changes/{questionId}/reject")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun rejectConfigChange(
        @PathVariable questionId: String,
        @RequestBody(required = false) input: SupervisorConfigChangeRejectInput?,
        http: HttpServletRequest,
    ) {
        supervisor.rejectConfigChange(input?.watchId, questionId, input?.comment, http.callerIdentity())
    }

    @PostMapping("/incidents/{incidentId}/sequence")
    fun sequence(@PathVariable incidentId: String, @RequestBody input: SequenceInput): SequencingAck =
        supervisor.sequence(incidentId, input.waitFor, input.reason)
}

@RestController
@RequestMapping("/api/durable")
class WatchController(
    private val watchService: WatchService,
    private val sweepService: SweepService,
    private val adapters: SourceAdapters,
    private val sweeps: SweepRepository,
    private val incidents: IncidentRepository,
    private val ledger: JudgeLedger,
    private val clock: Clock,
    private val scheduler: AgentOsScheduler,
    /** "Ready to run?" of a watch; null in fixtures that never ask. */
    private val setup: io.whozoss.durable.pipeline.SetupCheckService? = null,
) {
    @PostMapping("/datadog/inspect")
    fun inspect(@RequestBody request: InspectRequest, http: HttpServletRequest): DashboardInspection =
        watchService.inspect(request.dashboard, DatadogAccess(request.namespaceId, http.callerIdentity()))

    @PostMapping("/inspect")
    fun inspectSource(@RequestBody request: GenericInspectRequest, http: HttpServletRequest): InspectResult =
        watchService.inspect(request.kind, request.url, request.namespaceId, http.callerIdentity())

    /** Cheap kind detection of a pasted text (no I/O), used while typing; null kind when nothing recognises it. */
    @PostMapping("/detect")
    fun detect(@RequestBody request: DetectRequest): DetectView =
        adapters.detect(request.url)?.let { DetectView(it.kind, it.label) } ?: DetectView(null, null)

    /** The kinds with an adapter, for the watch form (the kind choice, its inspect hint, its options and action fields). */
    @GetMapping("/source-kinds")
    fun sourceKinds(): List<SourceKindView> = adapters.all().map {
        SourceKindView(
            kind = it.kind,
            label = it.label,
            profile = it.kind.profile,
            inspectHint = it.inspectHint,
            options = it.options,
            examples = it.examples,
            actionFields = actionFieldsOf(it.kind),
            modes = when {
                it.kind.alertOnly -> listOf(WatchMode.ALERT)
                it.kind == SourceKind.GITHUB_ISSUES -> listOf(WatchMode.ALERT, WatchMode.FIX)
                else -> WatchMode.entries
            },
            modesNote = if (it.kind.alertOnly) WatchService.unsupportedActionReason(it.kind, WatchMode.FIX) else null,
        )
    }

    private fun actionFieldsOf(kind: SourceKind): List<String> = when {
        kind == SourceKind.GITHUB_ISSUES -> listOf("mode", "slackChannel", "notifyUser", "workflowType")
        kind.alertOnly -> listOf("mode", "slackChannel", "notifyUser")
        kind.profile == TriageProfile.TICKET ->
            listOf("mode", "slackChannel", "notifyUser", "workflowType", "ticketTransitions.onStart", "ticketTransitions.onPullRequest")
        else -> listOf("mode", "jiraProjectKey", "slackChannel", "notifyUser", "workflowType")
    }

    @GetMapping("/watches")
    fun list(): List<WatchSummary> = watchService.list().map(::summary)

    @PostMapping("/watches")
    @ResponseStatus(HttpStatus.CREATED)
    fun create(@RequestBody input: WatchInput, request: HttpServletRequest): Watch =
        watchService.create(input, request.callerIdentity())

    @GetMapping("/watches/{id}")
    fun get(@PathVariable id: String): WatchSummary = summary(watchService.get(id))

    /** What the watch needs (tools, agents, workflows, judge, Slack) against what exists for its owner; runs nothing. */
    @GetMapping("/watches/{id}/setup")
    fun setup(@PathVariable id: String): io.whozoss.durable.pipeline.SetupView =
        (setup ?: throw IllegalStateException("setup check unavailable")).check(watchService.get(id))

    @PutMapping("/watches/{id}")
    fun update(@PathVariable id: String, @RequestBody input: WatchInput): Watch = watchService.update(id, input)

    @DeleteMapping("/watches/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    fun delete(@PathVariable id: String) = watchService.delete(id)

    @PostMapping("/watches/{id}/start")
    fun start(@PathVariable id: String): Watch = watchService.start(id)

    /** A Slack feedback watch stops previewing and answers for real, from now on. */
    @PostMapping("/watches/{id}/go-live")
    fun goLive(@PathVariable id: String): Watch = watchService.goLive(id)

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
    ): List<WorkItem> = incidents.findByWatch(id, status?.toSet())
        .filter { category == null || it.category in category }
        .filter { criticalOnly != true || it.critical }
        .sortedWith(compareByDescending<WorkItem> { it.status.open }.thenByDescending { it.impact })

    /** How the judge's triage of a Slack feedback watch compares with its triagers' corrections. */
    @GetMapping("/watches/{id}/feedback-quality")
    fun feedbackQuality(@PathVariable id: String): io.whozoss.durable.pipeline.FeedbackQuality =
        io.whozoss.durable.pipeline.FeedbackQuality.of(incidents.findByWatch(id))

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
    fun incident(@PathVariable id: String): WorkItem = incidents.findById(id) ?: throw NotFoundException("Incident $id not found")

    @PostMapping("/incidents/{id}/mute")
    fun mute(@PathVariable id: String): WorkItem = transition(id, IncidentStatus.MUTED, "muted from the cockpit")

    @PostMapping("/incidents/{id}/reopen")
    fun reopen(@PathVariable id: String): WorkItem = sweepService.reopen(id)

    @PostMapping("/incidents/{id}/resolve")
    fun resolve(@PathVariable id: String): WorkItem = transition(id, IncidentStatus.RESOLVED, "resolved from the cockpit")

    @PostMapping("/incidents/{id}/pull-request")
    fun pullRequest(@PathVariable id: String, @RequestBody input: PullRequestInput): WorkItem =
        sweepService.recordPullRequest(id, input.url, input.number)

    private fun transition(id: String, status: IncidentStatus, note: String): WorkItem {
        val incident = incidents.findById(id) ?: throw NotFoundException("Incident $id not found")
        return incidents.save(incident.withStatus(status, clock.instant(), note))
    }

    private fun summary(watch: Watch): WatchSummary {
        val all = incidents.findByWatch(watch.id)
        val last = sweeps.findByWatch(watch.id, 1).firstOrNull()
        val startOfDay = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
        val today = sweeps.findByWatch(watch.id, 200).filter { it.createdAt >= startOfDay }
        val schedule = liveSchedule(scheduler, watch)
        return WatchSummary(
            watch = watch,
            openIncidents = all.count { it.status.open },
            criticalOpen = all.count { it.status.open && it.critical },
            lastSweep = last?.let { SweepView(it, it.audit) },
            costTodayUsd = today.sumOf { it.cost.judgeUsd },
            nextSweepAt = schedule?.nextRunAt,
            scheduleEnabled = schedule?.enabled,
        )
    }
}
