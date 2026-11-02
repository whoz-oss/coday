package io.whozoss.durable.pipeline

import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.datadog.DashboardInspection
import io.whozoss.durable.datadog.DashboardParser
import io.whozoss.durable.datadog.DatadogAccess
import io.whozoss.durable.datadog.DatadogClient
import io.whozoss.durable.domain.DashboardTarget
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.store.WatchRepository
import org.springframework.stereotype.Service
import java.time.Clock
import java.util.UUID

/** What the cockpit sends to create or edit a watch. */
data class WatchInput(
    val name: String,
    val namespaceId: String,
    /** Dashboard id (`abc-def-ghi`) or a Datadog dashboard URL. */
    val dashboard: String,
    /** Source ids to watch; empty = every log source of the dashboard. */
    val sourceIds: List<String> = emptyList(),
    val schedule: WatchSchedule = WatchSchedule(),
    val rules: WatchRules = WatchRules(),
    val actions: WatchActions = WatchActions(),
    val agentConfigId: String? = null,
)

/**
 * Watches CRUD plus start / stop, which only drive the watch's AgentOS ScheduledPrompt
 * (coday-durable has no scheduler of its own).
 */
@Service
class WatchService(
    private val watches: WatchRepository,
    private val datadog: DatadogClient,
    private val scheduler: AgentOsScheduler,
    private val clock: Clock,
) {
    fun inspect(dashboard: String, access: DatadogAccess): DashboardInspection {
        val id = dashboardId(dashboard)
        val inspection = DashboardParser.parse(datadog.getDashboard(id, access))
        return inspection.copy(url = inspection.url?.let { if (it.startsWith("http")) it else null } ?: datadog.dashboardUrl(id))
    }

    fun create(input: WatchInput, owner: String?): Watch {
        validate(input)
        val inspection = inspect(input.dashboard, DatadogAccess(input.namespaceId, owner))
        val now = clock.instant()
        return watches.save(
            Watch(
                id = UUID.randomUUID().toString(),
                name = input.name.trim(),
                namespaceId = input.namespaceId,
                owner = owner,
                dashboard = DashboardTarget(inspection.dashboardId, inspection.title, inspection.url),
                sources = inspection.sources.map { it.copy(enabled = input.sourceIds.isEmpty() || it.id in input.sourceIds) },
                schedule = input.schedule,
                rules = input.rules,
                actions = input.actions,
                status = WatchStatus.PAUSED,
                agentConfigId = input.agentConfigId,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    fun update(id: String, input: WatchInput): Watch {
        validate(input)
        val current = get(id)
        val dashboardChanged = dashboardId(input.dashboard) != current.dashboard.dashboardId
        val sources = if (dashboardChanged) {
            inspect(input.dashboard, DatadogAccess(input.namespaceId, current.owner)).sources
        } else {
            current.sources
        }.map { it.copy(enabled = input.sourceIds.isEmpty() || it.id in input.sourceIds) }
        val dashboard = if (dashboardChanged) {
            inspect(input.dashboard, DatadogAccess(input.namespaceId, current.owner)).let { DashboardTarget(it.dashboardId, it.title, it.url) }
        } else {
            current.dashboard
        }
        val updated = current.copy(
            name = input.name.trim(),
            dashboard = dashboard,
            sources = sources,
            schedule = input.schedule,
            rules = input.rules,
            actions = input.actions,
            agentConfigId = input.agentConfigId,
            updatedAt = clock.instant(),
        )
        // Keep the AgentOS schedule in step (interval, days, prompt).
        if (updated.scheduledPromptId != null) scheduler.upsert(updated, enabled = updated.status == WatchStatus.ACTIVE)
        return watches.save(updated)
    }

    /** Re-reads the dashboard: new widgets appear (disabled), cursors and choices of known ones are kept. */
    fun refreshSources(id: String): Watch {
        val current = get(id)
        val fresh = inspect(current.dashboard.dashboardId, DatadogAccess(current.namespaceId, current.owner))
        val known = current.sources.associateBy { it.id }
        val merged = fresh.sources.map { source ->
            known[source.id]?.let { source.copy(enabled = it.enabled, cursor = it.cursor) } ?: source.copy(enabled = false)
        }
        return watches.save(current.copy(sources = merged, dashboard = current.dashboard.copy(title = fresh.title), updatedAt = clock.instant()))
    }

    fun start(id: String): Watch {
        val watch = get(id)
        val promptId = scheduler.upsert(watch, enabled = true)
        if (watch.scheduledPromptId != null) scheduler.setEnabled(watch.copy(scheduledPromptId = promptId), true)
        return watches.save(watch.copy(scheduledPromptId = promptId, status = WatchStatus.ACTIVE, updatedAt = clock.instant()))
    }

    fun stop(id: String): Watch {
        val watch = get(id)
        scheduler.setEnabled(watch, false)
        return watches.save(watch.copy(status = WatchStatus.PAUSED, updatedAt = clock.instant()))
    }

    fun delete(id: String) {
        val watch = get(id)
        runCatching { scheduler.delete(watch) }
        watches.delete(id)
    }

    fun get(id: String): Watch = watches.findById(id) ?: throw NotFoundException("Watch $id not found")

    fun list(): List<Watch> = watches.findAll()

    private fun validate(input: WatchInput) {
        require(input.name.isNotBlank()) { "name is required" }
        require(input.namespaceId.isNotBlank()) { "namespaceId is required" }
        require(input.schedule.everyMinutes in 1..1440) { "schedule.everyMinutes must be between 1 and 1440" }
        require(input.rules.criticalScore in 0.0..1.0) { "rules.criticalScore must be between 0 and 1" }
        require(input.rules.minOccurrences >= 1) { "rules.minOccurrences must be >= 1" }
        input.rules.ignorePatterns.forEach { pattern ->
            require(runCatching { Regex(pattern) }.isSuccess) { "invalid ignore pattern: $pattern" }
        }
    }

    companion object {
        private val DASHBOARD_URL = Regex("/dashboard/([a-z0-9]{3}-[a-z0-9]{3}-[a-z0-9]{3})")
        private val DASHBOARD_ID = Regex("^[a-z0-9]{3}-[a-z0-9]{3}-[a-z0-9]{3}$")

        fun dashboardId(input: String): String {
            val trimmed = input.trim()
            if (DASHBOARD_ID.matches(trimmed)) return trimmed
            return DASHBOARD_URL.find(trimmed)?.groupValues?.get(1)
                ?: throw IllegalArgumentException("Not a Datadog dashboard id or URL: $input")
        }
    }
}
