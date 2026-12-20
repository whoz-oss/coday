package io.whozoss.durable.support

import io.whozoss.durable.agentos.AgentOsAgentOption
import io.whozoss.durable.agentos.AgentOsDirectory
import io.whozoss.durable.agentos.AgentOsNamespaceOption
import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.agentos.NamespaceAccess
import io.whozoss.durable.agentos.ScheduleState
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.factory.FactoryRunsAdapter
import io.whozoss.durable.factory.FactoryScopes
import io.whozoss.durable.github.GithubActionsAdapter
import io.whozoss.durable.github.GithubClient
import io.whozoss.durable.github.GithubIssuesAdapter
import io.whozoss.durable.jira.JiraAdapter
import io.whozoss.durable.pipeline.ForbiddenException
import io.whozoss.durable.pipeline.IssueTriagePolicy
import io.whozoss.durable.pipeline.RunTriagePolicy
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.pipeline.SteeringService
import io.whozoss.durable.pipeline.SteeringWatchRequest
import io.whozoss.durable.pipeline.SweepService
import io.whozoss.durable.pipeline.TicketTriagePolicy
import io.whozoss.durable.pipeline.TriagePolicies
import io.whozoss.durable.pipeline.WatchService
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant

/** What an AgentOS scheduler would have been asked: any call at all is a side effect the steering tools must justify. */
class RecordingScheduler : AgentOsScheduler {
    val calls = mutableListOf<String>()
    override fun upsert(watch: Watch, enabled: Boolean): String {
        calls += "upsert:${watch.id}:$enabled"
        return "sp-1"
    }
    override fun setEnabled(watch: Watch, enabled: Boolean) {
        calls += "setEnabled:${watch.id}:$enabled"
    }
    override fun delete(watch: Watch) {
        calls += "delete:${watch.id}"
    }
    override fun schedule(watch: Watch): ScheduleState? = null
}

/** Namespace access by owner: an id is never enough, the owner must be listed for it. */
class FakeNamespaceAccess(var allowed: Map<String, Set<String>>) : NamespaceAccess {
    val checks = mutableListOf<Pair<String, String>>()
    override fun require(namespaceId: String, owner: String) {
        checks += namespaceId to owner
        if (namespaceId !in allowed[owner].orEmpty()) throw ForbiddenException("You cannot use namespace $namespaceId (fake).")
    }
}

/** The namespaces AgentOS would list for the owner: a name given by an agent is resolved against them. */
class FakeDirectory(val namespaces: List<AgentOsNamespaceOption>) : AgentOsDirectory {
    override fun namespaces(owner: String?): List<AgentOsNamespaceOption> = namespaces
    override fun agents(namespaceId: String, owner: String?): List<AgentOsAgentOption> = emptyList()
}

/** A [SteeringService] on in-memory stores, a fake Jira and recording fakes: nothing external can be reached. */
class SteeringFixture(
    allowed: Map<String, Set<String>> = mapOf("alice" to setOf(NS, DEST), "bob" to setOf("ns-bob")),
) {
    val clock = MutableClock(Instant.parse("2026-01-01T10:00:00Z"))
    val watches = InMemoryWatchRepository()
    val incidents = InMemoryIncidentRepository()
    val sweeps = InMemorySweepRepository()
    val scheduler = RecordingScheduler()
    val jira = FakeJira()
    val appTools = FakeAppTools()
    val github = FakeGithub()
    val factorySupervision = FakeFactorySupervision()
    val access = FakeNamespaceAccess(allowed)
    val properties = DurableProperties(
        agentos = DurableProperties.AgentOs(agentConfigId = "scheduler-agent"),
        slack = DurableProperties.Slack(botToken = "xoxb-test"),
    )
    val adapters = SourceAdapters(
        listOf(
            JiraAdapter(properties, jira, appTools),
            GithubIssuesAdapter(properties, GithubClient(properties, github), incidents),
            GithubActionsAdapter(properties, GithubClient(properties, github), incidents),
            FactoryRunsAdapter(properties, factorySupervision, incidents, FactoryScopes(properties, factorySupervision, access)),
        ),
    )
    val watchService = WatchService(watches, adapters, scheduler, clock)
    val judge = FakeJudge()
    val notifier = RecordingNotifier()
    val factory = FakeFactory()
    val tickets = FakeTickets()
    val cases = FakeAgentOsCases()

    /** The real sweep engine on the same stores, for sweep_watch: its Slack, Factory and Jira writes are recording fakes. */
    val sweepService = SweepService(
        watches, sweeps, incidents, InMemoryCheckpointRepository(), InMemoryJudgeLedger(), adapters,
        TriagePolicies(listOf(TicketTriagePolicy(incidents, judge), IssueTriagePolicy(incidents, judge), RunTriagePolicy(incidents))),
        notifier, factory, tickets, jacksonObjectMapper().registerModule(JavaTimeModule()), clock, properties,
    )
    val runRecords = InMemoryRunRecordRepository()
    val activity = io.whozoss.durable.pipeline.ActivityService(
        properties, runRecords, watches, incidents, notifier, clock, InMemoryCheckpointRepository(), InMemoryJudgeLedger(),
    )
    val service = SteeringService(
        watchService, access, incidents, sweeps, judge, properties,
        sweepService = sweepService, factory = factory, cases = cases, activity = activity,
    )

    /** The same service, resolving namespace names against [namespaces]. */
    fun serviceWithDirectory(namespaces: List<AgentOsNamespaceOption>) = SteeringService(
        watchService, access, incidents, sweeps, judge, properties,
        sweepService = sweepService, directory = FakeDirectory(namespaces), factory = factory, cases = cases,
    )

    /** Everything a proposal needs for an ALERT watch of Jira tickets. */
    fun request(
        name: String = "CSM bugs",
        namespaceId: String = NS,
        url: String = "project = CS AND type = Bug",
    ) = SteeringWatchRequest(name = name, namespaceId = namespaceId, url = url, slackChannel = "#csm")

    companion object {
        const val NS = "6f1c2a3e-4b5d-4e6f-8a7b-9c0d1e2f3a4b"
        const val DEST = "0f8fad5b-d9cb-469f-a165-70867728950e"
    }
}
