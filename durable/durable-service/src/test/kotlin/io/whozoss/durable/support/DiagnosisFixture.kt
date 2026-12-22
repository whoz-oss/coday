package io.whozoss.durable.support

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.FailureAnalysis
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.PhaseStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SweepPhase
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.factory.FactoryEvidence
import io.whozoss.durable.factory.FactoryRunsAdapter
import io.whozoss.durable.factory.FactoryScopes
import io.whozoss.durable.factory.FailureEvidenceCollector
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.pipeline.FailureDiagnosisService
import io.whozoss.durable.pipeline.FailureDiagnosisState
import io.whozoss.durable.pipeline.RunTriagePolicy
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.pipeline.SweepRun
import io.whozoss.durable.pipeline.SweepService
import io.whozoss.durable.pipeline.TriagePolicies
import io.whozoss.durable.store.SweepRepository
import java.time.Duration
import java.time.Instant

/** A Slack that records, in the shared [journal], the moment a message is accepted, so a test can prove the ORDER of the side effects. */
class JournalNotifier(private val journal: MutableList<String>) : Notifier {
    var accept = true
    val sent = mutableListOf<Pair<String?, String>>()
    var attempts = 0

    override fun send(channel: String?, text: String): Boolean {
        attempts++
        if (!accept) return false
        journal += "slack"
        sent += channel to text
        return true
    }

    fun count(text: String) = sent.count { text in it.second }
}

/**
 * A sweep store that can fail on demand, to prove what a crash leaves behind: when [failOnGatherDone] is armed, the save that marks GATHER as DONE throws once. That
 * is the real window of the engine: GATHER has already saved its checkpoint AND moved the cursors of the sources, the phase is not marked done yet.
 */
class FaultySweepRepository(private val inner: SweepRepository) : SweepRepository by inner {
    var failOnGatherDone = false
    var failOnTriageDone = false

    override fun save(sweep: Sweep): Sweep {
        if (failOnTriageDone && sweep.phase(SweepPhase.TRIAGE).status == PhaseStatus.DONE) {
            failOnTriageDone = false
            throw IllegalStateException("injected: history saved before TRIAGE was marked done")
        }
        if (failOnGatherDone && sweep.phase(SweepPhase.GATHER).status == PhaseStatus.DONE) {
            failOnGatherDone = false
            throw IllegalStateException("injected: the service died after the cursor was saved, before GATHER was marked done")
        }
        return inner.save(sweep)
    }
}

/**
 * The real sweep engine, the Factory executions adapter, the REAL failure diagnosis service and its evidence collector, on in-memory stores, with a
 * fake Factory (read only), a fake AgentOS and a fake Jira: every side effect is recorded in [journal] in the order it happened. A watch sweeps every
 * minute so a test moves the clock by minutes.
 */
class DiagnosisFixture(
    val properties: DurableProperties = props(),
) {
    val journal = mutableListOf<String>()
    val start: Instant = Instant.parse("2026-01-01T10:00:00Z")
    val clock = MutableClock(start)
    val watches = InMemoryWatchRepository()
    val sweeps = InMemorySweepRepository()

    /** What the services write their sweeps to: [sweeps] behind a fault that a test can arm. */
    val faulty = FaultySweepRepository(sweeps)
    val incidents = InMemoryIncidentRepository()
    val checkpoints = InMemoryCheckpointRepository()
    val ledger = InMemoryJudgeLedger()
    val factory = FakeFactorySupervision()
    val workflows = FakeFactory()
    val notifier = JournalNotifier(journal)
    val tickets = FakeTickets()
    val agentOs = FakeAgentOsCases(journal)
    val jira = FakeDiagnosisTickets(journal)
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())

    /** Namespaces the owner may read (none by default: a watch of ONE namespace, the legacy scope, needs no authorization). */
    val access = FakeNamespaceAccess(emptyMap())
    fun scopesFor(p: DurableProperties) = FactoryScopes(p, factory, access)

    fun serviceFor(p: DurableProperties): SweepService {
        val diagnosis = FailureDiagnosisService(p, agentOs, FailureEvidenceCollector(p, factory, scopesFor(p)), jira, notifier, incidents, clock)
        return SweepService(
            watches, faulty, incidents, checkpoints, ledger,
            SourceAdapters(listOf(FactoryRunsAdapter(p, factory, incidents, scopesFor(p)))),
            TriagePolicies(listOf(RunTriagePolicy(incidents))),
            notifier, workflows, tickets, mapper, clock, p, diagnosis,
        )
    }

    val service = serviceFor(properties)

    fun sweep(minutes: Long, using: SweepService = service): SweepRun {
        clock.now = start.plus(Duration.ofMinutes(minutes))
        return using.run(WATCH_ID, SweepTrigger.AGENT)
    }

    fun watch(
        response: FailureResponse = FailureResponse.DIAGNOSE_AND_TICKET,
        agent: String? = "Architect",
        project: String? = "OPS",
        baseline: Boolean = false,
    ) = Watch(
        id = WATCH_ID, name = "Factory", namespaceId = "ns", owner = "alice@example.com",
        origin = WatchOrigin(SourceKind.FACTORY_RUNS, "factory", "Factory executions"),
        sources = listOf(WatchSource(id = FactoryRunsAdapter.SOURCE_ID, kind = SourceKind.FACTORY_RUNS, title = "Factory executions", query = "factory")),
        schedule = WatchSchedule(everyMinutes = 1),
        rules = WatchRules(baseline = baseline),
        actions = WatchActions(
            mode = WatchMode.ALERT, slackChannel = "#factory", notifyUser = "U123",
            failureAnalysis = FailureAnalysis(response, agent, project),
        ),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    )

    /** A failed standalone workflow whose attempt (E1) is the evidence an architect can cite. */
    fun fail(id: String) {
        factory.workflows += factory.workflow(id, "failed")
        factory.attempts[id] = listOf(factory.attempt("a-$id", "build", "failed", failure = "BUILD_FAILED"))
    }

    fun withEvidence(id: String, facts: String) {
        factory.evidence[id] = listOf(FactoryEvidence("build", "build", "fail", facts))
    }

    fun item(id: String) = incidents.items.values.single { it.fingerprint == "factory-workflow:ns:$id" }

    fun state(id: String) = FailureDiagnosisState.of(item(id).attributes)!!

    fun caseOf(id: String) = state(id).caseId

    /** Nothing was written in Factory (no run started, no retry, no answer) and no log-incident Jira ticket was made: Factory was only ever read. */
    fun assertNoFactoryWrite() {
        check(workflows.starts.isEmpty()) { "a Factory run was started" }
        check(tickets.created.isEmpty() && tickets.transitions.isEmpty() && tickets.comments.isEmpty()) { "a log-incident ticket was written" }
        val allowed = setOf("listRuns", "getRun", "listWorkflows", "getWorkflow", "attempts", "openInteractions", "agentQuestions", "blockers", "evidence")
        check(factory.calls.all { it.first in allowed }) { "unexpected Factory operation: ${factory.calls.map { it.first }.toSet() - allowed}" }
    }

    /** What the architect answers: the JSON asked for. */
    fun answer(
        classification: String,
        refs: String = "\"E1\"",
        summary: String = "The build step fails.",
        confidence: String = "ESTABLISHED",
    ) =
        """{"classification":"$classification","summary":"$summary","cause":"the build fails with BUILD_FAILED","causeConfidence":"$confidence","remediation":"fix the build","evidenceRefs":[$refs]}"""

    companion object {
        const val WATCH_ID = "w1"

        fun props(
            maxStartsPerSweep: Int = 2,
            maxInFlight: Int = 3,
            maxPerDay: Int = 20,
            maxTicketAttempts: Int = 3,
            maxStartAttempts: Int = 3,
        ) = DurableProperties(
            jira = DurableProperties.Jira(siteUrl = "https://acme.atlassian.net"),
            diagnosis = DurableProperties.Diagnosis(
                maxStartsPerSweep = maxStartsPerSweep, maxInFlight = maxInFlight, maxPerDay = maxPerDay,
                maxTicketAttempts = maxTicketAttempts, maxStartAttempts = maxStartAttempts,
            ),
        )
    }
}
