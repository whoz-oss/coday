package io.whozoss.durable.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.datadog.DatadogAccess
import io.whozoss.durable.datadog.DatadogClient
import io.whozoss.durable.datadog.LogEvent
import io.whozoss.durable.datadog.LogPage
import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.factory.FactoryWorkflows
import io.whozoss.durable.factory.WorkflowStart
import io.whozoss.durable.factory.WorkflowState
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.judge.Judged
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.pipeline.LogGroup
import io.whozoss.durable.tracker.TicketOutcome
import io.whozoss.durable.tracker.TicketTracker
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/** A clock tests can move. */
class MutableClock(var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

class FakeDatadog : DatadogClient {
    var events: List<LogEvent> = emptyList()
    var dashboard: JsonNode = ObjectMapper().createObjectNode()
    var failNext = false
    val queries = mutableListOf<Triple<String, Instant, Instant>>()

    override fun getDashboard(dashboardId: String, access: DatadogAccess): JsonNode = dashboard

    override fun searchLogs(query: String, from: Instant, to: Instant, maxEvents: Int, access: DatadogAccess): LogPage {
        if (failNext) {
            failNext = false
            error("Datadog down")
        }
        queries += Triple(query, from, to)
        val inWindow = events.filter { !it.timestamp.isBefore(from) && it.timestamp.isBefore(to) }
        return LogPage(inWindow.take(maxEvents), truncated = inWindow.size > maxEvents)
    }

    override fun logExplorerUrl(query: String, from: Instant, to: Instant): String = "https://dd/logs?q=$query"
    override fun dashboardUrl(dashboardId: String): String = "https://dd/dashboard/$dashboardId"
}

/** Deterministic judge: criticality and category decided by the service name. */
class FakeJudge(
    var criticalityByService: Map<String, Double> = emptyMap(),
    var categoryByService: Map<String, IncidentCategory> = emptyMap(),
    var same: Boolean = false,
    override val enabled: Boolean = true,
) : Judge {
    var calls = 0
    private val at = Instant.parse("2026-01-01T00:00:00Z")

    override fun criticality(group: LogGroup, scope: JudgeScope): Judged<Double?> {
        calls++
        val score = criticalityByService[group.service] ?: 0.2
        return Judged(score, JudgeVerdict("criticality", "1", score.toString(), score, "fake", at))
    }

    override fun sameIncident(a: LogGroup, b: String, scope: JudgeScope): Judged<Boolean> {
        calls++
        return Judged(same, JudgeVerdict("same-incident", "1", same.toString(), null, "fake", at))
    }

    override fun fixability(group: LogGroup, scope: JudgeScope): Judged<IncidentCategory> {
        calls++
        val category = categoryByService[group.service] ?: IncidentCategory.CODE
        return Judged(category, JudgeVerdict("fixability", "1", category.name, null, "fake", at))
    }
}

class RecordingNotifier : Notifier {
    val messages = mutableListOf<Pair<String?, String>>()
    override fun send(channel: String?, text: String): Boolean {
        messages += channel to text
        return true
    }
}

class FakeFactory : FactoryWorkflows {
    val states = mutableMapOf<String, WorkflowState>()
    /** (workflowType, ticket, idempotencyKey) of every start. */
    val starts = mutableListOf<Triple<String, String, String>>()
    var startError: String? = null

    override fun get(namespaceId: String, workflowId: String): WorkflowState =
        states[workflowId] ?: WorkflowState(true, "running", null, null)

    override fun start(namespaceId: String, workflowType: String, title: String, ticket: String, idempotencyKey: String): WorkflowStart {
        startError?.let { return WorkflowStart(null, it) }
        starts += Triple(workflowType, ticket, idempotencyKey)
        return WorkflowStart("wf-${starts.size}")
    }
}

class FakeTickets : TicketTracker {
    var error: String? = null
    val created = mutableListOf<String>()

    override fun ensureTicket(watch: Watch, incident: Incident): TicketOutcome {
        error?.let { return TicketOutcome(null, it) }
        created += incident.id
        return TicketOutcome("${watch.actions.jiraProjectKey}-${created.size}")
    }
}
