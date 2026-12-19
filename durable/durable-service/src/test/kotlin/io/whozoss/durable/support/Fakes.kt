package io.whozoss.durable.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.datadog.DatadogAccess
import io.whozoss.durable.datadog.DatadogClient
import io.whozoss.durable.datadog.LogEvent
import io.whozoss.durable.datadog.LogPage
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.ReadinessCriterion
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.factory.FactoryWorkflows
import io.whozoss.durable.factory.FactoryWorkflowOption
import io.whozoss.durable.factory.WorkflowStart
import io.whozoss.durable.factory.WorkflowState
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.judge.Judged
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.tracker.CommentOutcome
import io.whozoss.durable.tracker.JiraApi
import io.whozoss.durable.tracker.JiraIssue
import io.whozoss.durable.tracker.JiraResult
import io.whozoss.durable.tracker.JiraTransition
import io.whozoss.durable.tracker.ParsedSearch
import io.whozoss.durable.tracker.TicketOutcome
import io.whozoss.durable.tracker.TicketTracker
import io.whozoss.durable.tracker.TransitionOutcome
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

    /** Called at the start of every log search: lets a test act while a sweep is running. */
    var onSearch: () -> Unit = {}
    val queries = mutableListOf<Triple<String, Instant, Instant>>()

    override fun getDashboard(dashboardId: String, access: DatadogAccess): JsonNode = dashboard

    override fun searchLogs(query: String, from: Instant, to: Instant, maxEvents: Int, access: DatadogAccess): LogPage {
        onSearch()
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

    /** The tickets asked about readiness, in order. */
    val readinessAsked = mutableListOf<Candidate>()

    /** What the judge says of a ticket (null = it cannot answer). Ready unless a test says otherwise. */
    var readinessAnswer: (Candidate) -> ReadinessAnswer? = { ReadinessAnswer(ReadinessVerdict.READY, emptyList(), "fake: ready") }

    override fun readiness(ticket: Candidate, criteria: List<ReadinessCriterion>, scope: JudgeScope): Judged<ReadinessAnswer?> {
        calls++
        readinessAsked += ticket
        val answer = readinessAnswer(ticket)
        return Judged(answer, answer?.let { JudgeVerdict("readiness", "1", it.verdict.name, null, it.reason, at) })
    }

    /** The feedback messages asked about, in order. */
    val feedbackAsked = mutableListOf<Candidate>()

    /** What the judge says of a feedback message (null = it cannot answer). Cannot answer unless a test says otherwise. */
    var feedbackAnswer: (Candidate) -> io.whozoss.durable.domain.FeedbackAnswer? = { null }

    /** The precedents given with each feedback question, in order. */
    val feedbackPrecedents = mutableListOf<List<io.whozoss.durable.domain.FeedbackPrecedent>>()

    override fun feedback(
        message: Candidate,
        scope: JudgeScope,
        precedents: List<io.whozoss.durable.domain.FeedbackPrecedent>,
    ): Judged<io.whozoss.durable.domain.FeedbackAnswer?> {
        calls++
        feedbackAsked += message
        feedbackPrecedents += precedents
        val answer = feedbackAnswer(message)
        return Judged(answer, answer?.let { JudgeVerdict("feedback", "1", it.classification.name, it.probability, "fake", at) })
    }

    override fun criticality(group: Candidate, scope: JudgeScope): Judged<Double?> {
        calls++
        val score = criticalityByService[group.service] ?: 0.2
        return Judged(score, JudgeVerdict("criticality", "1", score.toString(), score, "fake", at))
    }

    override fun sameIncident(a: Candidate, b: String, scope: JudgeScope): Judged<Boolean> {
        calls++
        return Judged(same, JudgeVerdict("same-incident", "1", same.toString(), null, "fake", at))
    }

    override fun fixability(group: Candidate, scope: JudgeScope): Judged<IncidentCategory> {
        calls++
        val category = categoryByService[group.service] ?: IncidentCategory.CODE
        return Judged(category, JudgeVerdict("fixability", "1", category.name, null, "fake", at))
    }
}

class RecordingNotifier : Notifier {
    val messages = mutableListOf<Pair<String?, String>>()

    /** Called at the start of every send (NOTIFY phase, after GATHER): lets a test act while a sweep is running. */
    var onSend: () -> Unit = {}
    override fun send(channel: String?, text: String): Boolean {
        onSend()
        messages += channel to text
        return true
    }
}

class FakeFactory : FactoryWorkflows {
    val states = mutableMapOf<String, WorkflowState>()
    /** Optional matches returned by [findLatestForTicket], keyed by ticket key. */
    val latestByTicket = mutableMapOf<String, io.whozoss.durable.factory.FactoryWorkflowMatch>()
    /** (workflowType, ticket, idempotencyKey) of every start. */
    val starts = mutableListOf<Triple<String, String, String>>()
    var startError: String? = null

    /** Namespace received by every start / get. */
    val startNamespaces = mutableListOf<String>()
    val getNamespaces = mutableListOf<String>()

    /** The workflow definitions Factory would list. */
    var registered: List<FactoryWorkflowOption> = emptyList()

    override fun definitions(): List<FactoryWorkflowOption> = registered

    override fun get(namespaceId: String, workflowId: String): WorkflowState {
        getNamespaces += namespaceId
        return states[workflowId] ?: WorkflowState(true, "running", null, null)
    }

    override fun findLatestForTicket(
        preferredNamespaceId: String,
        ticket: String,
        currentWorkflowId: String?,
        owner: String?,
    ): io.whozoss.durable.factory.FactoryWorkflowMatch? = latestByTicket[ticket]

    /** The `initialRequest` of every start that passed one, by idempotency key. */
    val initialRequests = mutableMapOf<String, String>()

    override fun start(
        namespaceId: String,
        workflowType: String,
        title: String,
        ticket: String,
        idempotencyKey: String,
        owner: String?,
        initialRequest: String?,
    ): WorkflowStart {
        initialRequest?.let { initialRequests[idempotencyKey] = it }
        return start(namespaceId, workflowType, title, ticket, idempotencyKey, owner)
    }

    override fun start(namespaceId: String, workflowType: String, title: String, ticket: String, idempotencyKey: String): WorkflowStart {
        startError?.let { return WorkflowStart(null, it) }
        startNamespaces += namespaceId
        starts += Triple(workflowType, ticket, idempotencyKey)
        return WorkflowStart("wf-${starts.size}")
    }
}

/** AgentOS app tool calls answered by [answer], every call recorded as (owner, tool, payload). */
class FakeAppTools(var answer: (String, Map<String, Any?>) -> AppToolResult = { _, _ -> AppToolResult(true, "") }) : AppTools {
    val calls = mutableListOf<Triple<String?, String, Map<String, Any?>>>()

    override fun call(namespaceId: String, owner: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
        calls += Triple(owner, toolName, payload)
        return answer(toolName, payload)
    }

    fun called(tool: String) = calls.filter { it.second == tool }
}

/** One call received by [FakeJira]: who it ran for, which operation, its arguments by name. */
data class JiraCall(val owner: String?, val op: String, val args: Map<String, Any?>)

/**
 * A tiny stateful Jira behind [JiraApi]: search (what is not Done), transitions of a ticket, transition, status.
 * Operation names recorded in [calls]: `search`, `issueStatus`, `transitions`, `transition`, `comment`, `create`.
 */
class FakeJira : JiraApi {
    val statuses = linkedMapOf<String, String>()
    val calls = mutableListOf<JiraCall>()
    val comments = mutableListOf<Pair<String, String>>()

    /** Set: Jira refuses every comment with this failure. */
    var commentFailure: JiraResult.Failure? = null

    /** What Jira answers for a ticket instead of the defaults; `updatedAt` moves by itself when a comment is added. */
    val summaries = mutableMapOf<String, String>()
    val descriptions = mutableMapOf<String, String>()
    val updatedAt = mutableMapOf<String, Instant>()
    private var commentCount = 0

    /** False: Jira offers no transition from the current status. */
    var transitionsAvailable = true

    /** (id, name, status reached) */
    val transitions = listOf(Triple("11", "Start progress", "In Progress"), Triple("21", "Send to review", "Technical Review"))

    fun called(op: String) = calls.filter { it.op == op }

    override fun search(namespaceId: String, owner: String?, jql: String, maxResults: Int): JiraResult<ParsedSearch> {
        calls += JiraCall(owner, "search", mapOf("jql" to jql, "maxResults" to maxResults))
        val issues = statuses.filter { it.value != "Done" }.map { (key, status) ->
            JiraIssue(
                key = key,
                summary = summaries[key] ?: "Export fails for $key",
                status = status,
                priority = "High",
                assignee = "Jane",
                description = descriptions[key] ?: "Customer Acme cannot export, contact jane@acme.com",
                created = Instant.parse("2026-01-01T09:00:00Z"),
                updated = updatedAt[key] ?: Instant.parse("2026-01-01T09:30:00Z"),
            )
        }
        return JiraResult.Ok(ParsedSearch(issues.take(maxResults), recognised = true, more = issues.size > maxResults))
    }

    override fun issueStatus(namespaceId: String, owner: String?, issueKey: String): JiraResult<String?> {
        calls += JiraCall(owner, "issueStatus", mapOf("issueKey" to issueKey))
        return statuses[issueKey]?.let { JiraResult.Ok(it) } ?: JiraResult.Failure("HTTP_CLIENT_ERROR", "no issue $issueKey")
    }

    override fun transitions(namespaceId: String, owner: String?, issueKey: String): JiraResult<List<JiraTransition>> {
        calls += JiraCall(owner, "transitions", mapOf("issueKey" to issueKey))
        return JiraResult.Ok(
            if (transitionsAvailable) transitions.map { (id, name, to) -> JiraTransition(id, name, to) } else emptyList(),
        )
    }

    override fun transition(namespaceId: String, owner: String?, issueKey: String, transitionId: String): JiraResult<Unit> {
        calls += JiraCall(owner, "transition", mapOf("issueKey" to issueKey, "transitionId" to transitionId))
        val reached = transitions.firstOrNull { it.first == transitionId }?.third
        if (reached == null || issueKey !in statuses) {
            return JiraResult.Failure("HTTP_CLIENT_ERROR", "bad transition request $issueKey / $transitionId")
        }
        statuses[issueKey] = reached
        return JiraResult.Ok(Unit)
    }

    override fun comment(namespaceId: String, owner: String?, issueKey: String, text: String): JiraResult<Unit> {
        calls += JiraCall(owner, "comment", mapOf("issueKey" to issueKey, "text" to text))
        commentFailure?.let { return it }
        comments += issueKey to text
        // Our own comment moves Jira's `updated`: nothing may be decided on it.
        updatedAt[issueKey] = Instant.parse("2026-01-01T10:00:00Z").plusSeconds(60L * ++commentCount)
        return JiraResult.Ok(Unit)
    }

    override fun create(
        namespaceId: String,
        owner: String?,
        project: String,
        issueType: String,
        summary: String,
        descriptionMarkdownOrText: String,
        labels: List<String>,
    ): JiraResult<String> {
        calls += JiraCall(owner, "create", mapOf("project" to project, "issueType" to issueType, "summary" to summary, "labels" to labels))
        return JiraResult.Ok("$project-${called("create").size}")
    }
}

class FakeTickets : TicketTracker {
    var error: String? = null
    val created = mutableListOf<String>()

    /** (ticket, target) of every transition; `transitionError` makes them fail. */
    val transitions = mutableListOf<Pair<String, String>>()
    var transitionError: String? = null

    /** (ticket, text) of every comment; `commentError` makes them fail. */
    val comments = mutableListOf<Pair<String, String>>()
    var commentError: String? = null

    override fun comment(watch: Watch, incident: WorkItem, text: String): CommentOutcome {
        commentError?.let { return CommentOutcome(null, it) }
        comments += (incident.jiraKey ?: "?") to text
        return CommentOutcome("commented ${incident.jiraKey}")
    }

    override fun transition(watch: Watch, incident: WorkItem, target: String): TransitionOutcome {
        transitionError?.let { return TransitionOutcome(null, it) }
        transitions += (incident.jiraKey ?: "?") to target
        return TransitionOutcome(target, status = target)
    }

    override fun ensureTicket(watch: Watch, incident: WorkItem): TicketOutcome {
        error?.let { return TicketOutcome(null, it) }
        created += incident.id
        return TicketOutcome("${watch.actions.jiraProjectKey}-${created.size}")
    }
}
