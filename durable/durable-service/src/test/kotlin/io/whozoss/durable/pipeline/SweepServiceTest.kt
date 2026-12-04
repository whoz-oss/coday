package io.whozoss.durable.pipeline

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.datadog.DatadogLogsAdapter
import io.whozoss.durable.datadog.LogEvent
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.PhaseStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepPhase
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.domain.factoryNamespaceId
import io.whozoss.durable.factory.WorkflowState
import io.whozoss.durable.support.FakeDatadog
import io.whozoss.durable.support.FakeFactory
import io.whozoss.durable.support.FakeJudge
import io.whozoss.durable.support.FakeTickets
import io.whozoss.durable.support.InMemoryCheckpointRepository
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemoryJudgeLedger
import io.whozoss.durable.support.InMemorySweepRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import io.whozoss.durable.support.RecordingNotifier
import java.time.Duration
import java.time.Instant
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SweepServiceTest {
    private val start = Instant.parse("2026-01-01T10:00:00Z")
    private val clock = MutableClock(start)
    private val watches = InMemoryWatchRepository()
    private val sweeps = InMemorySweepRepository()
    private val incidents = InMemoryIncidentRepository()
    private val checkpoints = InMemoryCheckpointRepository()
    private val ledger = InMemoryJudgeLedger()
    private val datadog = FakeDatadog()
    private val judge = FakeJudge(
        criticalityByService = mapOf("api" to 0.9, "batch" to 0.3),
        categoryByService = mapOf("api" to IncidentCategory.CODE),
    )
    private val notifier = RecordingNotifier()
    private val factory = FakeFactory()
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule())

    private val tickets = FakeTickets()
    private val adapters = SourceAdapters(listOf(DatadogLogsAdapter(datadog, DurableProperties())))
    private val policies = TriagePolicies(listOf(LogTriagePolicy(incidents, judge)))

    /** coday-durable creates the ticket, starts the workflow and closes the sweep itself: the only executor. */
    private val service = SweepService(
        watches, sweeps, incidents, checkpoints, ledger, adapters, policies, notifier, factory, tickets, mapper, clock, DurableProperties(),
    )

    private val watch = Watch(
        id = "w1", name = "Prod API", namespaceId = "ns",
        origin = WatchOrigin(SourceKind.DATADOG_LOGS, "abc-def-ghi", "API errors"),
        sources = listOf(WatchSource(id = "1", title = "errors", query = "env:prod", config = mapOf("widgetId" to "1"))),
        schedule = WatchSchedule(everyMinutes = 15),
        rules = WatchRules(minOccurrences = 3, criticalScore = 0.7),
        actions = WatchActions(mode = WatchMode.FIX, jiraProjectKey = "BUG", slackChannel = "#alerts"),
        status = WatchStatus.ACTIVE,
        createdAt = start, updatedAt = start,
    )

    private fun events(service: String, message: String, count: Int, at: Instant) = (1..count).map { i ->
        LogEvent(
            id = "$service-$message-$i-$at", timestamp = at.plusSeconds(i.toLong()), service = service, status = "error",
            host = "h", message = "$message for user $i", errorKind = "BoomException", errorMessage = "$message for user $i",
        )
    }

    @BeforeTest
    fun setUp() {
        watches.save(watch)
        datadog.events = events("api", "Order failed", 5, start.minusSeconds(600)) +
            events("batch", "Job slow", 4, start.minusSeconds(600)) +
            events("api", "Rare glitch", 1, start.minusSeconds(600))
    }

    @Test
    fun `a sweep groups, gates, judges, records incidents, performs its actions in code and closes itself`() {
        val run = service.run("w1", SweepTrigger.AGENT)

        assertFalse(run.alreadySwept)
        assertEquals(SweepStatus.COMPLETED, run.sweep.status)
        assertTrue(run.sweep.phases.all { it.status == PhaseStatus.DONE })
        assertEquals(10, run.sweep.counts.events)
        assertEquals(3, run.sweep.counts.groups)
        assertEquals(2, run.sweep.counts.gated) // "Rare glitch" is under minOccurrences
        assertEquals(1, run.sweep.counts.critical)

        val api = incidents.items.values.single { it.service == "api" }
        assertTrue(api.critical)
        assertEquals(IncidentCategory.CODE, api.category)
        assertEquals(5, api.occurrences)
        assertTrue(api.samples.none { "user" !in it.message })
        val batch = incidents.items.values.single { it.service == "batch" }
        assertFalse(batch.critical)

        // The ticket and the workflow were done by the sweep itself, in plan order.
        assertEquals(listOf(ActionKind.CREATE_TICKET, ActionKind.START_WORKFLOW), run.sweep.actions.map { it.kind })
        assertTrue(run.sweep.actions.all { it.settled })
        assertEquals(1, tickets.created.size)
        assertEquals(listOf(Triple("bug-fix", "BUG-1", "durable-${api.fingerprint}-0")), factory.starts)

        // Slack got the detection, cursors moved to the window end.
        assertTrue(notifier.messages.any { it.second.contains("1 critical incident") })
        assertEquals(start, watches.findById("w1")!!.sources.single().cursorInstant)
    }

    @Test
    fun `a Start during the gather is not overwritten, the sweep only moves the cursors and lastSweepAt`() {
        watches.save(watch.copy(status = WatchStatus.PAUSED))
        datadog.onSearch = {
            watches.save(watches.findById("w1")!!.copy(status = WatchStatus.ACTIVE, scheduledPromptId = "sp-1"))
        }

        service.run("w1", SweepTrigger.MANUAL)

        val stored = watches.findById("w1")!!
        assertEquals("sp-1", stored.scheduledPromptId)
        assertEquals(WatchStatus.ACTIVE, stored.status)
        assertEquals(start, stored.sources.single().cursorInstant)
        assertEquals(start, stored.lastSweepAt)
    }

    @Test
    fun `a Stop and an edit after the gather are not overwritten by the lastSweepAt write`() {
        watches.save(watch.copy(scheduledPromptId = "sp-1"))
        notifier.onSend = {
            notifier.onSend = {}
            watches.save(watches.findById("w1")!!.copy(status = WatchStatus.PAUSED, name = "Renamed"))
        }

        service.run("w1", SweepTrigger.MANUAL)

        val stored = watches.findById("w1")!!
        assertEquals(WatchStatus.PAUSED, stored.status)
        assertEquals("Renamed", stored.name)
        assertEquals("sp-1", stored.scheduledPromptId)
        assertEquals(start, stored.sources.single().cursorInstant)
        assertEquals(start, stored.lastSweepAt)
    }

    @Test
    fun `a watch deleted during the sweep is not written back`() {
        datadog.onSearch = { watches.delete("w1") }

        service.run("w1", SweepTrigger.MANUAL)

        assertNull(watches.findById("w1"))
    }

    @Test
    fun `a slot is swept once, a retried delivery of the same slot replays it and runs nothing twice`() {
        val first = service.run("w1", SweepTrigger.AGENT)
        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        assertTrue(first.sweep.audit.missing.isEmpty())
        assertFalse("complete_sweep" in first.sweep.audit.expected)

        val again = service.run("w1", SweepTrigger.AGENT)

        assertTrue(again.alreadySwept)
        assertEquals(first.sweep.id, again.sweep.id)
        assertTrue("Already swept" in again.message)
        assertEquals(1, tickets.created.size)
        assertEquals(1, factory.starts.size)
    }

    @Test
    fun `a sweep whose action failed stalls with its reason, a retried delivery of the slot does not redo it, the next slot does`() {
        tickets.error = "Jira create failed (AUTHORIZATION_REQUIRED): authorize integration 'ATLASSIAN'"
        val first = service.run("w1", SweepTrigger.AGENT)
        assertEquals(SweepStatus.STALLED, first.sweep.status)
        assertTrue(first.sweep.audit.missing.any { it.startsWith("create_ticket:") })

        val replay = service.run("w1", SweepTrigger.AGENT)
        assertTrue(replay.alreadySwept)
        assertEquals(first.sweep.id, replay.sweep.id)

        tickets.error = null
        clock.now = start.plus(Duration.ofMinutes(15))
        datadog.events = emptyList()
        val next = service.run("w1", SweepTrigger.AGENT)
        assertEquals(SweepStatus.COMPLETED, next.sweep.status)
        assertEquals(listOf(ActionKind.CREATE_TICKET, ActionKind.START_WORKFLOW), next.sweep.actions.map { it.kind })
    }

    @Test
    fun `a sweep left RUNNING by a dead service is marked stalled by the next slot`() {
        val dead = sweeps.save(
            io.whozoss.durable.domain.Sweep(
                id = "dead", watchId = "w1", slot = "20260101T0945", status = SweepStatus.RUNNING,
                createdAt = start.minusSeconds(900), updatedAt = start.minusSeconds(900),
            ),
        )

        service.run("w1", SweepTrigger.AGENT)

        val old = sweeps.findById(dead.id)!!
        assertEquals(SweepStatus.STALLED, old.status)
        assertTrue(old.error!!.contains("interrupted"))
    }

    @Test
    fun `a failed phase resumes from its checkpoint without re-reading Datadog`() {
        // RECONCILE ok, GATHER fails on Datadog.
        datadog.failNext = true
        val failed = service.run("w1", SweepTrigger.AGENT)
        assertEquals(SweepStatus.FAILED, failed.sweep.status)
        assertEquals(PhaseStatus.FAILED, failed.sweep.phase(SweepPhase.GATHER).status)

        val resumed = service.run("w1", SweepTrigger.AGENT)
        assertEquals(failed.sweep.id, resumed.sweep.id)
        assertTrue(resumed.sweep.phases.all { it.status == PhaseStatus.DONE })
        assertEquals(1, datadog.queries.size)
    }

    @Test
    fun `known incidents reuse their verdicts, a fixed incident that comes back is reopened`() {
        val first = service.run("w1", SweepTrigger.AGENT)
        val incidentId = incidents.items.values.single { it.service == "api" }.id
        assertEquals("wf-1", incidents.findById(incidentId)!!.workflowId)
        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        val callsAfterFirst = judge.calls

        // Factory opened the PR: the next sweep reconciles it.
        factory.states["wf-1"] = WorkflowState(true, "completed", "https://github.com/acme/api/pull/7", 7)
        clock.now = start.plus(Duration.ofMinutes(15))
        datadog.events = emptyList()
        service.run("w1", SweepTrigger.AGENT)
        val inReview = incidents.findById(incidentId)!!
        assertEquals(IncidentStatus.IN_REVIEW, inReview.status)
        assertEquals(7, inReview.pullRequestNumber)
        assertTrue(notifier.messages.any { "PR <https://github.com/acme/api/pull/7|#7>" in it.second })

        // Quiet for a day → resolved; then the same error again → reopened with a regression flag.
        clock.now = start.plus(Duration.ofHours(25))
        service.run("w1", SweepTrigger.AGENT)
        assertEquals(IncidentStatus.RESOLVED, incidents.findById(incidentId)!!.status)

        clock.now = start.plus(Duration.ofHours(26))
        datadog.events = events("api", "Order failed", 5, clock.now.minusSeconds(300))
        service.run("w1", SweepTrigger.AGENT)
        val reopened = incidents.findById(incidentId)!!
        assertEquals(1, reopened.reopenCount)
        // The regression got a new ticket and a new workflow, under a new idempotency key.
        assertEquals("durable-${reopened.fingerprint}-1", factory.starts.last().third)
        assertEquals(2, factory.starts.size)
        // Criticality and category were reused, not judged again.
        assertEquals(callsAfterFirst, judge.calls)
    }

    @Test
    fun `a paused watch does nothing for the schedule, a manual sweep of a paused watch still runs`() {
        watches.save(watch.copy(status = WatchStatus.PAUSED))
        val paused = service.run("w1", SweepTrigger.AGENT)
        assertTrue(paused.alreadySwept)
        assertTrue(sweeps.items.isEmpty())

        watches.save(watch.copy(status = WatchStatus.PAUSED, actions = watch.actions.copy(mode = WatchMode.ALERT)))
        val manual = service.run("w1", SweepTrigger.MANUAL)
        assertEquals(SweepStatus.COMPLETED, manual.sweep.status)
        assertTrue(manual.sweep.audit.missing.isEmpty())
        assertEquals(manual.sweep.audit.expected, manual.sweep.audit.done)
    }

    @Test
    fun `the PR step declares its PR by ticket once, Slack gets the number and the summary`() {
        service.run("w1", SweepTrigger.AGENT)
        val ticket = incidents.items.values.single { it.service == "api" }.jiraKey!!
        notifier.messages.clear()

        val url = "https://github.com/acme/api/pull/17"
        val declared = service.recordPullRequestForTicket(ticket, url, 17, "Null order id on retry; guard added + regression test.")
        assertEquals(IncidentStatus.IN_REVIEW, declared.status)
        assertEquals(17, declared.pullRequestNumber)
        val (channel, text) = notifier.messages.single()
        assertEquals("#alerts", channel)
        assertTrue("#17" in text && url in text && "ticket $ticket" in text && "regression test" in text)

        // Retried tool call: nothing changes, no second message.
        service.recordPullRequestForTicket(ticket, url, 17, "again")
        assertEquals(1, notifier.messages.size)

        assertFailsWith<NotFoundException> { service.recordPullRequestForTicket("NOPE-1", url, 17, null) }
    }

    @Test
    fun `the sweep creates the ticket, starts the workflow and closes itself`() {
        val run = service.run("w1", SweepTrigger.AGENT)

        assertEquals(SweepStatus.COMPLETED, run.sweep.status)
        assertTrue(run.sweep.audit.missing.isEmpty())
        assertEquals(PhaseStatus.DONE, run.sweep.phase(SweepPhase.ACT).status)
        assertEquals("2 done, 0 failed", run.sweep.phase(SweepPhase.ACT).note)
        // The message is what AgentOS shows as the summary of the scheduled Case.
        assertTrue("completed" in run.message && run.sweep.summary!! in run.message, run.message)

        val api = incidents.items.values.single { it.service == "api" }
        assertEquals("BUG-1", api.jiraKey)
        assertEquals("wf-1", api.workflowId)
        assertEquals(IncidentStatus.FIXING, api.status)
        assertEquals(listOf(Triple("bug-fix", "BUG-1", "durable-${api.fingerprint}-0")), factory.starts)
        assertTrue(notifier.messages.any { "BUG-1" in it.second })
    }

    @Test
    fun `a sweep stored by the agent executor, with its executor and complete_sweep step, still reads`() {
        val run = service.run("w1", SweepTrigger.AGENT)
        val stored = mapper.writeValueAsString(run.sweep).dropLast(1) + ""","executor":"AGENT"}"""

        val read = mapper.readValue(stored, io.whozoss.durable.domain.Sweep::class.java)

        assertEquals(run.sweep.id, read.id)
        assertTrue(read.audit.missing.isEmpty())
    }

    @Test
    fun `a direct action that fails stalls the sweep with its reason, the next slot does it`() {
        tickets.error = "Jira create failed (AUTHORIZATION_REQUIRED): authorize integration 'ATLASSIAN'"
        val first = service.run("w1", SweepTrigger.AGENT)

        assertEquals(SweepStatus.STALLED, first.sweep.status)
        assertTrue("AUTHORIZATION_REQUIRED" in first.sweep.error!!)
        val (ticket, workflow) = first.sweep.actions
        assertEquals(false, ticket.settled)
        assertEquals("no ticket key yet", workflow.error)
        assertTrue(factory.starts.isEmpty())
        val api = incidents.items.values.single { it.service == "api" }
        assertEquals(IncidentStatus.DETECTED, api.status)

        // Authorized in the meantime: the next sweep plans both actions again from state and does them.
        tickets.error = null
        clock.now = start.plus(Duration.ofMinutes(15))
        datadog.events = emptyList()
        val next = service.run("w1", SweepTrigger.AGENT)
        assertEquals(SweepStatus.COMPLETED, next.sweep.status)
        assertEquals(IncidentStatus.FIXING, incidents.findById(api.id)!!.status)
    }

    @Test
    fun `a source kind without adapter fails the sweep with a clear message, nothing crashes`() {
        watches.save(watch.copy(sources = listOf(WatchSource(id = "j", kind = SourceKind.JIRA, title = "squad", query = "project = X"))))

        val run = service.run("w1", SweepTrigger.MANUAL)

        assertEquals(SweepStatus.FAILED, run.sweep.status)
        assertTrue("No adapter for source kind JIRA" in run.sweep.error!!)
        assertEquals(PhaseStatus.FAILED, run.sweep.phase(SweepPhase.GATHER).status)
        assertTrue(incidents.items.isEmpty())
    }

    @Test
    fun `a sweep stored before the ACT phase existed still reads and resumes`() {
        val run = service.run("w1", SweepTrigger.AGENT)
        val legacy = run.sweep.copy(phases = run.sweep.phases.filter { it.phase != SweepPhase.ACT })
        assertEquals(PhaseStatus.PENDING, legacy.phase(SweepPhase.ACT).status)
        assertTrue(legacy.phases.all { it.status == PhaseStatus.DONE })
    }

    private val factoryNamespace = "0f8fad5b-d9cb-469f-a165-70867728950e"

    @Test
    fun `the workflow starts and is read in the Factory destination namespace when the watch has one`() {
        watches.save(watch.copy(actions = watch.actions.copy(factoryNamespaceId = " $factoryNamespace ")))

        service.run("w1", SweepTrigger.AGENT)
        assertEquals(listOf(factoryNamespace), factory.startNamespaces)

        // Reconcile follows the run in the same namespace (the PR tracking depends on it).
        factory.states["wf-1"] = WorkflowState(true, "completed", "https://github.com/acme/api/pull/7", 7)
        clock.now = start.plus(Duration.ofMinutes(15))
        datadog.events = emptyList()
        service.run("w1", SweepTrigger.AGENT)

        assertEquals(listOf(factoryNamespace), factory.getNamespaces.distinct())
        assertEquals(IncidentStatus.IN_REVIEW, incidents.items.values.single { it.service == "api" }.status)
    }

    @Test
    fun `without a Factory destination, or with a blank one, the watch namespace is used`() {
        service.run("w1", SweepTrigger.AGENT)
        assertEquals(listOf("ns"), factory.startNamespaces)

        assertEquals("ns", watch.factoryNamespaceId)
        assertEquals("ns", watch.copy(actions = watch.actions.copy(factoryNamespaceId = "  ")).factoryNamespaceId)
        assertEquals(factoryNamespace, watch.copy(actions = watch.actions.copy(factoryNamespaceId = factoryNamespace)).factoryNamespaceId)
    }

    @Test
    fun `a watch stored before the Factory destination existed is read with none`() {
        val stored = mapper.writeValueAsString(watch).replace(Regex("\"factoryNamespaceId\":[^,}]*,?"), "")
        assertFalse("factoryNamespaceId" in stored)

        assertEquals(null, mapper.readValue(stored, Watch::class.java).actions.factoryNamespaceId)
    }

    @Test
    fun `reconcile adopts a newly relaunched Factory workflow for a FAILED item and sends Slack alert on PR`() {
        val first = service.run("w1", SweepTrigger.AGENT)
        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        val item = incidents.items.values.single { it.service == "api" }
        assertEquals("wf-1", item.workflowId)

        // Mark the first run failed.
        factory.states["wf-1"] = WorkflowState(true, "failed", null, null, failureReason = "build broke")
        clock.now = start.plus(Duration.ofMinutes(15))
        datadog.events = emptyList()
        service.run("w1", SweepTrigger.AGENT)
        assertEquals(IncidentStatus.FAILED, incidents.findById(item.id)!!.status)

        // A new run is launched manually in Factory for BUG-1 and already opened a PR.
        factory.latestByTicket["BUG-1"] = io.whozoss.durable.factory.FactoryWorkflowMatch(
            workflowId = "wf-manual-2",
            namespaceId = "ns",
            status = "completed",
            pullRequestUrl = "https://github.com/acme/api/pull/42",
            pullRequestNumber = 42,
        )
        notifier.messages.clear()
        clock.now = start.plus(Duration.ofMinutes(30))
        service.run("w1", SweepTrigger.AGENT)

        val adopted = incidents.findById(item.id)!!
        assertEquals("wf-manual-2", adopted.workflowId)
        assertEquals(IncidentStatus.IN_REVIEW, adopted.status)
        assertEquals("https://github.com/acme/api/pull/42", adopted.pullRequestUrl)
        assertTrue(notifier.messages.any { "pull/42" in it.second })
    }
}
