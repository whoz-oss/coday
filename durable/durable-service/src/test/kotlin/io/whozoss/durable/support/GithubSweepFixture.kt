package io.whozoss.durable.support

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.github.GithubActionsAdapter
import io.whozoss.durable.github.GithubClient
import io.whozoss.durable.github.GithubIssuesAdapter
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.pipeline.IssueTriagePolicy
import io.whozoss.durable.pipeline.RunTriagePolicy
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.pipeline.SweepRun
import io.whozoss.durable.pipeline.SweepService
import io.whozoss.durable.pipeline.TicketTriagePolicy
import io.whozoss.durable.pipeline.TriagePolicies
import java.time.Duration
import java.time.Instant

/** A Slack that can refuse messages, to prove a message Slack refused is sent again, and only once it went. */
class FlakyNotifier : Notifier {
    var accept = true
    val sent = mutableListOf<Pair<String?, String>>()
    var attempts = 0

    override fun send(channel: String?, text: String): Boolean {
        attempts++
        if (!accept) return false
        sent += channel to text
        return true
    }
}

/**
 * The real sweep engine, the GitHub adapters and policies on in-memory stores, a fake GitHub and recording fakes for everything
 * that could write elsewhere (Jira tickets, Factory): a test can then prove nothing outside Slack was ever touched.
 * [serviceFor] builds another engine on the SAME stores (a restart, or other quotas).
 */
class GithubSweepFixture(val properties: DurableProperties = DurableProperties()) {
    val start: Instant = Instant.parse("2026-01-01T10:00:00Z")
    val clock = MutableClock(start)
    val watches = InMemoryWatchRepository()
    val sweeps = InMemorySweepRepository()
    val incidents = InMemoryIncidentRepository()
    val checkpoints = InMemoryCheckpointRepository()
    val ledger = InMemoryJudgeLedger()
    val judge = FakeJudge()
    val github = FakeGithub()
    val notifier = FlakyNotifier()
    val factory = FakeFactory()
    val tickets = FakeTickets()
    val jira = FakeJira()
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())

    fun adaptersFor(props: DurableProperties) = SourceAdapters(
        listOf(
            GithubIssuesAdapter(props, GithubClient(props, github), incidents),
            GithubActionsAdapter(props, GithubClient(props, github), incidents),
        ),
    )

    fun serviceFor(props: DurableProperties) = SweepService(
        watches, sweeps, incidents, checkpoints, ledger, adaptersFor(props),
        // The Jira policy is registered too: a GitHub watch must never reach it.
        TriagePolicies(listOf(IssueTriagePolicy(incidents, judge), RunTriagePolicy(incidents), TicketTriagePolicy(incidents, judge))),
        notifier, factory, tickets, mapper, clock, props,
    )

    val service = serviceFor(properties)

    fun sweep(minutes: Long, using: SweepService = service): SweepRun {
        clock.now = start.plus(Duration.ofMinutes(minutes))
        return using.run(WATCH_ID, SweepTrigger.AGENT)
    }

    fun issuesWatch(
        query: String = "repo:acme/app is:issue is:open label:bug",
        baseline: Boolean? = false,
        mode: WatchMode = WatchMode.ALERT,
    ) = Watch(
        id = WATCH_ID, name = "App bugs", namespaceId = "ns", owner = "alice@example.com",
        origin = WatchOrigin(SourceKind.GITHUB_ISSUES, "https://github.com/acme/app/issues", "GitHub issues"),
        sources = listOf(WatchSource(id = "gh-issues", kind = SourceKind.GITHUB_ISSUES, title = "Issues", query = query)),
        schedule = WatchSchedule(everyMinutes = 15),
        rules = WatchRules(baseline = baseline),
        actions = WatchActions(mode = mode, slackChannel = "#dev", notifyUser = "U123"),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    )

    fun runsWatch(
        config: Map<String, Any?> = mapOf("repo" to "acme/app", "branch" to "main"),
        baseline: Boolean? = false,
    ) = Watch(
        id = WATCH_ID, name = "App CI", namespaceId = "ns", owner = "alice@example.com",
        origin = WatchOrigin(SourceKind.GITHUB_ACTIONS, "https://github.com/acme/app/actions", "GitHub Actions"),
        sources = listOf(WatchSource(id = "gh-actions", kind = SourceKind.GITHUB_ACTIONS, title = "Runs", query = "repo:acme/app", config = config)),
        schedule = WatchSchedule(everyMinutes = 15),
        rules = WatchRules(baseline = baseline),
        actions = WatchActions(mode = WatchMode.ALERT, slackChannel = "#ci", notifyUser = "U123"),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    )

    fun item(fingerprint: String) = incidents.items.values.single { it.fingerprint == fingerprint }

    fun told(text: String) = notifier.sent.count { text in it.second }

    /** Nothing but Slack was touched: no Jira write, no Factory run, and only GET operations were called on GitHub. */
    fun assertOnlyReadsAndSlack() {
        check(tickets.created.isEmpty() && tickets.transitions.isEmpty() && tickets.comments.isEmpty()) { "a Jira ticket was written" }
        check(jira.calls.isEmpty()) { "Jira was called: ${jira.calls}" }
        check(factory.starts.isEmpty()) { "a Factory run was started" }
        val allowed = setOf(
            "searchIssues", "getIssue", "listIssueComments", "listWorkflowRuns", "listWorkflowRunsForWorkflow", "getWorkflowRun", "listWorkflowRunJobs",
        )
        check(github.calls.all { it.second in allowed }) { "unexpected GitHub operation: ${github.calls.map { it.second }.toSet() - allowed}" }
        check(incidents.items.values.all { it.jiraKey == null }) { "an item got a Jira key" }
    }

    companion object {
        const val WATCH_ID = "w1"
    }
}
