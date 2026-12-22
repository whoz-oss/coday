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
import io.whozoss.durable.factory.FactoryAttempt
import io.whozoss.durable.factory.FactoryBlocker
import io.whozoss.durable.factory.FactoryEscalation
import io.whozoss.durable.factory.FactoryEvidence
import io.whozoss.durable.factory.FactoryFragment
import io.whozoss.durable.factory.FactoryQuestion
import io.whozoss.durable.factory.FactoryRead
import io.whozoss.durable.factory.FactoryReadException
import io.whozoss.durable.factory.FactoryRun
import io.whozoss.durable.factory.FactoryRunsAdapter
import io.whozoss.durable.factory.FactoryScopes
import io.whozoss.durable.factory.FactorySupervision
import io.whozoss.durable.factory.FactoryWorkflow
import io.whozoss.durable.factory.FactoryWorkflowRead
import io.whozoss.durable.factory.FactoryWorkstream
import io.whozoss.durable.pipeline.RunTriagePolicy
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.pipeline.SweepRun
import io.whozoss.durable.pipeline.SweepService
import io.whozoss.durable.pipeline.TriagePolicies
import java.time.Duration
import java.time.Instant

/**
 * A tiny stateful Factory behind [FactorySupervision]: the lists, the details of one workflow, every call recorded as (operation, argument).
 * Failures are injected by operation, and the lists can be truncated. It has NO start / retry / answer / cancel: a test that needs one
 * of those cannot even compile against it, which is the point.
 */
class FakeFactorySupervision : FactorySupervision {
    val calls = mutableListOf<Pair<String, String>>()
    val runs = mutableListOf<FactoryRun>()
    val workflows = mutableListOf<FactoryWorkflow>()
    val attempts = mutableMapOf<String, List<FactoryAttempt>>()
    val interactions = mutableMapOf<String, List<FactoryQuestion>>()
    val questions = mutableMapOf<String, List<FactoryQuestion>>()
    val workflowState = mutableMapOf<String, String>()

    /** The real cost of a workflow (`/metrics`), by workflow id; none = Factory cannot price it (a read failure). */
    val costs = mutableMapOf<String, io.whozoss.durable.factory.FactoryRunCost>()

    /** Operations that fail, with the exception to throw (`listRuns`, `listWorkflows`, `attempts`, `getRun`...). */
    val failing = mutableMapOf<String, FactoryReadException>()

    /** Lists that Factory (or its bound) cut: the items it did not return, so that `truncated` is true. */
    var runsCut = 0
    var workflowsCut = false

    /** Detail lists Factory cut (`attempts`, `openInteractions`, `agentQuestions`): they answer `truncated`. */
    val cutDetails = mutableSetOf<String>()

    /** The workstreams of the registry, and whether Factory says it cut the list. */
    val workstreams = mutableListOf<FactoryWorkstream>()
    var workstreamsCut = false

    /** Namespaces whose lists fail (a whole namespace unreadable), by namespace id. */
    val failingNamespaces = mutableSetOf<String>()

    /** Runs and workflows of other namespaces than the default one: `ns` -> items. The default lists above answer every namespace not named here. */
    val runsByNamespace = mutableMapOf<String, MutableList<FactoryRun>>()
    val workflowsByNamespace = mutableMapOf<String, MutableList<FactoryWorkflow>>()

    fun called(operation: String) = calls.filter { it.first == operation }

    private fun enter(operation: String, argument: String) {
        calls += operation to argument
        failing[operation]?.let { throw it }
    }

    private fun enterNamespace(operation: String, namespaceId: String) {
        enter(operation, namespaceId)
        if (namespaceId in failingNamespaces) throw FactoryReadException("Factory 503 on $operation of $namespaceId")
    }

    override fun listWorkstreams(): FactoryRead<FactoryWorkstream> {
        enter("listWorkstreams", "")
        return FactoryRead(workstreams.toList(), truncated = workstreamsCut)
    }

    override fun listRuns(namespaceId: String, limit: Int): FactoryRead<FactoryRun> {
        enterNamespace("listRuns", namespaceId)
        val all = runsByNamespace[namespaceId] ?: runs
        return FactoryRead(all.take(limit), truncated = runsCut > 0 || all.size > limit)
    }

    override fun getRun(namespaceId: String, runId: String): FactoryRun {
        enter("getRun", runId)
        return (runsByNamespace[namespaceId] ?: runs).firstOrNull { it.runId == runId } ?: throw FactoryReadException("Factory 404 on the run $runId", notFound = true)
    }

    override fun listWorkflows(namespaceId: String, limit: Int): FactoryRead<FactoryWorkflow> {
        enterNamespace("listWorkflows", namespaceId)
        val all = workflowsByNamespace[namespaceId] ?: workflows
        return FactoryRead(all.take(limit), truncated = workflowsCut || all.size > limit)
    }

    override fun cost(namespaceId: String, workflowId: String): io.whozoss.durable.factory.FactoryRunCost {
        enter("cost", workflowId)
        return costs[workflowId] ?: throw FactoryReadException("Factory 503 on the metrics of $workflowId")
    }

    override fun getWorkflow(namespaceId: String, workflowId: String): FactoryWorkflowRead {
        enter("getWorkflow", workflowId)
        workflowState[workflowId]?.let { return FactoryWorkflowRead(it, null) }
        val found = (workflowsByNamespace[namespaceId] ?: workflows).firstOrNull { it.workflowId == workflowId }
        return if (found != null) FactoryWorkflowRead("existing", found) else FactoryWorkflowRead("absent", null)
    }

    override fun attempts(namespaceId: String, workflowId: String): FactoryRead<FactoryAttempt> {
        enter("attempts", workflowId)
        return FactoryRead(attempts[workflowId].orEmpty(), "attempts" in cutDetails)
    }

    override fun openInteractions(namespaceId: String, workflowId: String): FactoryRead<FactoryQuestion> {
        enter("openInteractions", workflowId)
        return FactoryRead(interactions[workflowId].orEmpty(), "openInteractions" in cutDetails)
    }

    override fun agentQuestions(namespaceId: String, workflowId: String): FactoryRead<FactoryQuestion> {
        enter("agentQuestions", workflowId)
        return FactoryRead(questions[workflowId].orEmpty(), "agentQuestions" in cutDetails)
    }

    val blockers = mutableMapOf<String, List<FactoryBlocker>>()
    val evidence = mutableMapOf<String, List<FactoryEvidence>>()

    override fun blockers(namespaceId: String, workflowId: String): FactoryRead<FactoryBlocker> {
        enter("blockers", workflowId)
        return FactoryRead(blockers[workflowId].orEmpty(), "blockers" in cutDetails)
    }

    override fun evidence(namespaceId: String, workflowId: String): FactoryRead<FactoryEvidence> {
        enter("evidence", workflowId)
        return FactoryRead(evidence[workflowId].orEmpty(), "evidence" in cutDetails)
    }

    fun run(
        id: String,
        status: String = "running",
        escalation: FactoryEscalation? = null,
        fragments: List<FactoryFragment> = emptyList(),
        type: String = "forge-bmad",
        title: String = "Build the export",
    ) = FactoryRun(id, type, title, "CS-1", status, escalation, fragments)

    fun workflow(id: String, status: String = "running", type: String = "bug-fix", title: String = "Fix the export") =
        FactoryWorkflow(id, type, title, status)

    fun attempt(id: String, step: String, status: String = "waiting_human", since: Instant? = null, failure: String? = null, number: Int = 1) =
        FactoryAttempt(id, step, number, status, failure, since)

    fun question(id: String, step: String, attemptId: String? = null, prompt: String = "Which branch?") =
        FactoryQuestion(id, "agent-question", step, attemptId, prompt)

    fun interaction(id: String, step: String, prompt: String = "Approve the plan?") =
        FactoryQuestion(id, "interaction", step, null, prompt)
}

/**
 * The real sweep engine, the Factory executions adapter and the RUN policy on in-memory stores, a fake Factory, and recording fakes for
 * everything that could write elsewhere. A watch sweeps every minute so that a test can move the clock by minutes.
 */
class FactoryRunsFixture(val properties: DurableProperties = DurableProperties()) {
    val start: Instant = Instant.parse("2026-01-01T10:00:00Z")
    val clock = MutableClock(start)
    val watches = InMemoryWatchRepository()
    val sweeps = InMemorySweepRepository()
    val incidents = InMemoryIncidentRepository()
    val checkpoints = InMemoryCheckpointRepository()
    val ledger = InMemoryJudgeLedger()
    val judge = FakeJudge()
    val factory = FakeFactorySupervision()
    val workflows = FakeFactory()
    val notifier = FlakyNotifier()
    val tickets = FakeTickets()
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())

    /**
     * Which namespaces each owner may read, as the server would decide (the catalogue and the AgentOS read of the existing mechanism): by default none, so that
     * a watch of ONE namespace (the legacy scope) is what works without any authorization and every other scope has to be granted explicitly.
     */
    val access = FakeNamespaceAccess(emptyMap())
    val scopes = FactoryScopes(properties, factory, access)

    fun serviceFor(props: DurableProperties) = SweepService(
        watches, sweeps, incidents, checkpoints, ledger,
        SourceAdapters(listOf(FactoryRunsAdapter(props, factory, incidents, scopes))),
        TriagePolicies(listOf(RunTriagePolicy(incidents))),
        notifier, workflows, tickets, mapper, clock, props,
    )

    val service = serviceFor(properties)

    fun sweep(minutes: Long, using: SweepService = service): SweepRun {
        clock.now = start.plus(Duration.ofMinutes(minutes))
        return using.run(WATCH_ID, SweepTrigger.AGENT)
    }

    fun watch(delay: Int? = null, baseline: Boolean? = false, mode: WatchMode = WatchMode.ALERT) = Watch(
        id = WATCH_ID, name = "Factory", namespaceId = "ns", owner = "alice@example.com",
        origin = WatchOrigin(SourceKind.FACTORY_RUNS, "factory", "Factory executions"),
        sources = listOf(
            WatchSource(
                id = FactoryRunsAdapter.SOURCE_ID, kind = SourceKind.FACTORY_RUNS, title = "Factory executions", query = "factory",
                config = delay?.let { mapOf(FactoryRunsAdapter.WAIT_DELAY to it) } ?: emptyMap(),
            ),
        ),
        schedule = WatchSchedule(everyMinutes = 1),
        rules = WatchRules(baseline = baseline),
        actions = WatchActions(mode = mode, slackChannel = "#factory", notifyUser = "U123"),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    )

    fun item(fingerprint: String) = incidents.items.values.single { it.fingerprint == fingerprint }

    fun told(text: String) = notifier.sent.count { text in it.second }

    /** Nothing but Slack was written: no Jira write, no Factory run, and Factory was only ever read. */
    fun assertOnlyReadsAndSlack() {
        check(tickets.created.isEmpty() && tickets.transitions.isEmpty() && tickets.comments.isEmpty()) { "a Jira ticket was written" }
        check(workflows.starts.isEmpty()) { "a Factory run was started" }
        val allowed = setOf("listWorkstreams", "listRuns", "getRun", "listWorkflows", "getWorkflow", "attempts", "openInteractions", "agentQuestions", "blockers", "evidence")
        check(factory.calls.all { it.first in allowed }) { "unexpected Factory operation: ${factory.calls.map { it.first }.toSet() - allowed}" }
    }

    companion object {
        const val WATCH_ID = "w1"
        const val NS = "ns"
    }
}
