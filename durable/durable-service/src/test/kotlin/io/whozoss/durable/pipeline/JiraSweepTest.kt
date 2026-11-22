package io.whozoss.durable.pipeline

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.ReadinessRules
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.TicketTransitions
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.factory.FactoryWorkflows
import io.whozoss.durable.factory.WorkflowStart
import io.whozoss.durable.factory.WorkflowState
import io.whozoss.durable.jira.JiraAdapter
import io.whozoss.durable.support.FakeFactory
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeJira
import io.whozoss.durable.support.FakeJudge
import io.whozoss.durable.support.InMemoryCheckpointRepository
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemoryJudgeLedger
import io.whozoss.durable.support.InMemorySweepRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import io.whozoss.durable.support.RecordingNotifier
import io.whozoss.durable.tracker.JiraTickets
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The customer bug demo, end to end on fakes: a CSM ticket is detected, moved to "In Progress", a Factory
 * `bug-fix` starts for it; once the PR is open the ticket moves to "Technical Review" and Slack is told.
 */
class JiraSweepTest {
    private val start = Instant.parse("2026-01-01T10:00:00Z")
    private val clock = MutableClock(start)
    private val properties = DurableProperties(jira = DurableProperties.Jira(siteUrl = "https://acme.atlassian.net"))
    private val watches = InMemoryWatchRepository()
    private val incidents = InMemoryIncidentRepository()
    private val jira = FakeJira().also { it.statuses["CS-1"] = "To Do" }
    private val judge = FakeJudge()
    private val factory = FakeFactory()
    private val notifier = RecordingNotifier()

    private val service = SweepService(
        watches, InMemorySweepRepository(), incidents, InMemoryCheckpointRepository(), InMemoryJudgeLedger(),
        SourceAdapters(listOf(JiraAdapter(properties, jira, FakeAppTools()))),
        // The log policy is registered too, to prove the ticket watch never reaches the judge.
        TriagePolicies(listOf(LogTriagePolicy(incidents, judge), TicketTriagePolicy(incidents, judge))),
        notifier, factory, JiraTickets(properties, jira),
        jacksonObjectMapper().registerModule(JavaTimeModule()), clock, properties,
    )

    private val watch = Watch(
        id = "w1", name = "CSM bugs", namespaceId = "ns", owner = "csm@example.com",
        origin = WatchOrigin(SourceKind.JIRA, "filter = 10042", "Jira filter 10042"),
        sources = listOf(
            WatchSource(
                id = "filter-10042", kind = SourceKind.JIRA, title = "Customer bugs", query = "filter = 10042",
                config = mapOf("onlyMine" to false),
            ),
        ),
        schedule = WatchSchedule(everyMinutes = 15),
        // Readiness off: exactly the behaviour of the demo before the readiness analysis existed (see ReadinessSweepTest).
        rules = WatchRules(readiness = ReadinessRules(enabled = false)),
        actions = WatchActions(
            mode = WatchMode.FIX, slackChannel = "#csm", notifyUser = "U123",
            ticketTransitions = TicketTransitions(onStart = "In Progress", onPullRequest = "Technical Review"),
        ),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    )

    private fun sweep(minutes: Long): SweepRun {
        clock.now = start.plus(Duration.ofMinutes(minutes))
        return service.run("w1", SweepTrigger.AGENT)
    }

    private fun item() = incidents.items.values.single()

    @Test
    fun `ticket detected, moved to In Progress, workflow started, then PR found, Technical Review and Slack`() {
        watches.save(watch)

        // --- sweep 1: detection, transition onStart, START_WORKFLOW, no ticket creation, no judge -----------
        val first = sweep(0)
        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        assertEquals(listOf(ActionKind.TRANSITION_TICKET, ActionKind.START_WORKFLOW), first.sweep.actions.map { it.kind })
        assertEquals("In Progress", first.sweep.actions.first().target)

        val created = item()
        assertEquals("CS-1", created.jiraKey)
        assertEquals("CS-1", created.externalKey)
        assertEquals(SourceKind.JIRA, created.sourceKind)
        assertEquals(IncidentCategory.CODE, created.category)
        assertTrue(created.critical)
        assertEquals(IncidentStatus.FIXING, created.status)
        assertEquals("wf-1", created.workflowId)
        assertEquals(listOf("in progress"), created.appliedTransitions)
        assertEquals(listOf(Triple("bug-fix", "CS-1", "durable-jira:CS-1-0")), factory.starts)
        assertEquals("In Progress", jira.statuses["CS-1"])
        assertTrue(jira.called("create").isEmpty())
        assertEquals(0, judge.calls)
        assertEquals("https://acme.atlassian.net/browse/CS-1", created.datadogUrl)
        assertTrue(notifier.messages.any { "CS-1" in it.second })

        // Same slot again: nothing runs twice.
        assertTrue(service.run("w1", SweepTrigger.AGENT).alreadySwept)
        assertEquals(1, factory.starts.size)

        // --- sweep 2: the PR is open -> IN_REVIEW, Technical Review, Slack ------------------------------
        factory.states["wf-1"] = WorkflowState(true, "completed", "https://github.com/acme/api/pull/7", 7)
        notifier.messages.clear()
        val second = sweep(15)
        assertEquals(SweepStatus.COMPLETED, second.sweep.status)
        assertEquals(listOf(ActionKind.TRANSITION_TICKET), second.sweep.actions.map { it.kind })
        assertEquals("Technical Review", second.sweep.actions.single().target)

        val inReview = item()
        assertEquals(IncidentStatus.IN_REVIEW, inReview.status)
        assertEquals(7, inReview.pullRequestNumber)
        assertEquals(listOf("in progress", "technical review"), inReview.appliedTransitions)
        assertEquals("Technical Review", jira.statuses["CS-1"])
        val slack = notifier.messages.single { "PR <https://github.com/acme/api/pull/7|#7>" in it.second }
        assertEquals("#csm", slack.first)
        assertTrue("(ticket CS-1)" in slack.second && "<@U123>" in slack.second, slack.second)

        // --- sweep 3: nothing left to do, no second move, no second message -----------------------------
        val moves = jira.called("transition").size
        assertEquals(2, moves)
        notifier.messages.clear()
        val third = sweep(30)
        assertTrue(third.sweep.actions.isEmpty())
        assertEquals(moves, jira.called("transition").size)
        assertTrue(notifier.messages.isEmpty())
        assertEquals(1, factory.starts.size)
    }

    /** Sweep 0 starts wf-1, sweep 15 finds it failed: the item is FAILED and still carries its dead workflow id. */
    private fun failedItem(): WorkItem {
        watches.save(watch)
        sweep(0)
        factory.states["wf-1"] = WorkflowState(true, "failed", null, null)
        sweep(15)
        assertEquals(IncidentStatus.FAILED, item().status)
        assertEquals("wf-1", item().workflowId)
        return item()
    }

    @Test
    fun `a failed workflow reopened by hand starts a NEW run with a new idempotency key, once`() {
        val failed = failedItem()
        assertEquals(listOf("durable-jira:CS-1-0"), factory.starts.map { it.third })
        // The ticket went back to a status the start transition can leave (a human moved it).
        jira.statuses["CS-1"] = "To Do"

        val reopened = service.reopen(failed.id)

        assertEquals(IncidentStatus.DETECTED, reopened.status)
        assertNull(reopened.workflowId)
        assertEquals(1, reopened.reopenCount)
        assertTrue(reopened.appliedTransitions.isEmpty())
        assertEquals("CS-1", reopened.jiraKey)
        // The dead run stays traceable: in its FIXING history entry and in the reopen note.
        assertTrue(reopened.history.any { it.status == IncidentStatus.FIXING && it.note == "workflow wf-1" })
        assertTrue("wf-1" in reopened.history.last().note!!, reopened.history.last().note)

        // The same reopen again (double click) changes nothing more: the item is no longer FAILED.
        val again = service.reopen(failed.id)
        assertEquals(1, again.reopenCount)
        assertNull(again.workflowId)
        assertEquals(1, factory.starts.size)

        val next = sweep(30)

        assertEquals(SweepStatus.COMPLETED, next.sweep.status)
        assertEquals(listOf(ActionKind.TRANSITION_TICKET, ActionKind.START_WORKFLOW), next.sweep.actions.map { it.kind })
        assertEquals(listOf("durable-jira:CS-1-0", "durable-jira:CS-1-1"), factory.starts.map { it.third })
        val restarted = item()
        assertEquals(IncidentStatus.FIXING, restarted.status)
        assertEquals("wf-2", restarted.workflowId)
        assertEquals(listOf("in progress"), restarted.appliedTransitions)

        // Nothing starts again at the next sweeps.
        sweep(45)
        assertEquals(2, factory.starts.size)
    }

    @Test
    fun `a reopen never starts a second run while the first one is active, nor touches an item that has no failed workflow`() {
        watches.save(watch)
        sweep(0)
        val running = item()
        assertEquals(IncidentStatus.FIXING, running.status)

        // Reopening an item whose run is active keeps its workflow id and its counter: no second run, whatever happens next.
        val kept = service.reopen(running.id)
        assertEquals("wf-1", kept.workflowId)
        assertEquals(0, kept.reopenCount)
        assertEquals(listOf("in progress"), kept.appliedTransitions)
        sweep(15)
        assertEquals(1, factory.starts.size)

        // A resolved, muted or in-review item with a workflow keeps it too: only FAILED, or DETECTED with a run Factory says is over, is re-armed.
        listOf(IncidentStatus.RESOLVED, IncidentStatus.MUTED, IncidentStatus.IN_REVIEW).forEach { status ->
            incidents.save(item().copy(status = status, workflowId = "wf-1", reopenCount = 0))
            val result = service.reopen(item().id)
            assertEquals(IncidentStatus.DETECTED, result.status, status.name)
            assertEquals("wf-1", result.workflowId, status.name)
            assertEquals(0, result.reopenCount, status.name)
        }

        // A failed item that never had a workflow (nothing to forget) only changes its status.
        incidents.save(item().copy(status = IncidentStatus.FAILED, workflowId = null))
        assertEquals(0, service.reopen(item().id).reopenCount)

        assertFailsWith<NotFoundException> { service.reopen("nope") }
    }

    /** What the cockpit did before `reopen` lived in the service: the status only, the dead workflow id stays on the item. */
    private fun reopenedTheOldWay(): WorkItem {
        incidents.save(item().withStatus(IncidentStatus.DETECTED, clock.now, "reopened from the cockpit"))
        assertEquals(IncidentStatus.DETECTED, item().status)
        assertEquals("wf-1", item().workflowId)
        return item()
    }

    private fun serviceWith(client: FactoryWorkflows) = SweepService(
        watches, InMemorySweepRepository(), incidents, InMemoryCheckpointRepository(), InMemoryJudgeLedger(),
        SourceAdapters(listOf(JiraAdapter(properties, jira, FakeAppTools()))),
        TriagePolicies(listOf(LogTriagePolicy(incidents, judge), TicketTriagePolicy(incidents, judge))),
        notifier, client, JiraTickets(properties, jira),
        jacksonObjectMapper().registerModule(JavaTimeModule()), clock, properties,
    )

    @Test
    fun `an item reopened the old way is stuck, and the next reopen repairs it because Factory says its run failed`() {
        failedItem()
        val stuck = reopenedTheOldWay()

        // DETECTED with a workflow id: the sweep plans nothing, whatever the ticket looks like.
        val blocked = sweep(30)
        assertTrue(blocked.sweep.actions.isEmpty())
        assertEquals(1, factory.starts.size)
        assertEquals("wf-1", item().workflowId)

        val repaired = service.reopen(stuck.id)

        assertEquals(IncidentStatus.DETECTED, repaired.status)
        assertNull(repaired.workflowId)
        assertEquals(1, repaired.reopenCount)
        assertTrue(repaired.appliedTransitions.isEmpty())
        assertEquals("CS-1", repaired.jiraKey)
        assertTrue(repaired.history.any { it.status == IncidentStatus.FIXING && it.note == "workflow wf-1" })
        assertTrue("wf-1" in repaired.history.last().note!!, repaired.history.last().note)

        // A second call finds no workflow id left: nothing more changes.
        assertEquals(1, service.reopen(stuck.id).reopenCount)

        jira.statuses["CS-1"] = "To Do"
        val next = sweep(45)
        assertEquals(listOf(ActionKind.TRANSITION_TICKET, ActionKind.START_WORKFLOW), next.sweep.actions.map { it.kind })
        assertEquals(listOf("durable-jira:CS-1-0", "durable-jira:CS-1-1"), factory.starts.map { it.third })
        assertEquals("wf-2", item().workflowId)
        assertEquals(IncidentStatus.FIXING, item().status)

        sweep(60)
        assertEquals(2, factory.starts.size)
    }

    @Test
    fun `a cancelled run is re-armed too`() {
        watches.save(watch)
        sweep(0)
        reopenedTheOldWay()
        factory.states["wf-1"] = WorkflowState(true, "cancelled", null, null)

        val repaired = service.reopen(item().id)

        assertNull(repaired.workflowId)
        assertEquals(1, repaired.reopenCount)
    }

    @Test
    fun `a DETECTED item whose run is active, ended well, unknown, has a pull request or cannot be read is never reset`() {
        watches.save(watch)
        sweep(0)
        reopenedTheOldWay()
        val id = item().id

        fun assertKept(why: String, result: WorkItem) {
            assertEquals(IncidentStatus.DETECTED, result.status, why)
            assertEquals("wf-1", result.workflowId, why)
            assertEquals(0, result.reopenCount, why)
            assertEquals(listOf("in progress"), result.appliedTransitions, why)
        }

        // Factory's own answer for a run that is not over (FakeFactory answers `running` when nothing is set), then others that are not a failure.
        assertKept("running by default", service.reopen(id))
        listOf("running", "pending", "waiting_human", "blocked", "completed").forEach { status ->
            factory.states["wf-1"] = WorkflowState(true, status, null, null)
            assertKept(status, service.reopen(id))
        }
        // Factory does not know the run (exists = false): whatever status the answer carries, nothing is reset.
        factory.states["wf-1"] = WorkflowState(false, "failed", null, null)
        assertKept("unknown to Factory", service.reopen(id))
        // A failed run that opened a pull request is not re-armed: another run would duplicate it.
        factory.states["wf-1"] = WorkflowState(true, "failed", "https://github.com/acme/api/pull/7", 7)
        assertKept("failed with a pull request", service.reopen(id))
        // Factory cannot be asked.
        val down = serviceWith(object : FactoryWorkflows {
            override fun get(namespaceId: String, workflowId: String): WorkflowState = error("Factory down")
            override fun start(namespaceId: String, workflowType: String, title: String, ticket: String, idempotencyKey: String): WorkflowStart =
                error("a reopen never starts a run")
        })
        assertKept("Factory unreachable", down.reopen(id))

        // And a sweep after all this still starts nothing: the id is still on the item.
        sweep(30)
        assertEquals(1, factory.starts.size)
    }

    @Test
    fun `a start transition Jira refuses stalls the sweep but the workflow starts, the next sweep moves the ticket`() {
        watches.save(watch)
        jira.transitionsAvailable = false

        val first = sweep(0)

        assertEquals(SweepStatus.STALLED, first.sweep.status)
        assertTrue("has no transition named or leading to" in first.sweep.error!!, first.sweep.error)
        assertEquals(1, factory.starts.size)
        assertEquals(IncidentStatus.FIXING, item().status)
        assertTrue(item().appliedTransitions.isEmpty())

        jira.transitionsAvailable = true
        val next = sweep(15)
        assertEquals(SweepStatus.COMPLETED, next.sweep.status)
        assertEquals(listOf("in progress"), item().appliedTransitions)
        assertEquals("In Progress", jira.statuses["CS-1"])
        assertEquals(1, factory.starts.size)
    }

    @Test
    fun `a watch in ALERT mode only reports the ticket, no move, no workflow`() {
        watches.save(watch.copy(actions = watch.actions.copy(mode = WatchMode.ALERT)))

        val run = sweep(0)

        assertTrue(run.sweep.actions.isEmpty())
        assertTrue(factory.starts.isEmpty())
        assertTrue(jira.called("transition").isEmpty())
        assertEquals(IncidentStatus.TICKETED, item().status)
        assertTrue(notifier.messages.any { "CS-1" in it.second })
    }

    @Test
    fun `a ticket that leaves the filter before any work is muted, one with a workflow keeps being reconciled`() {
        watches.save(watch.copy(actions = watch.actions.copy(mode = WatchMode.ALERT)))
        sweep(0)
        jira.statuses["CS-1"] = "Done"
        sweep(15)
        assertEquals(IncidentStatus.MUTED, item().status)
        assertEquals("left the source", item().history.last().note)

        // With a workflow running, leaving the source changes nothing and the PR is still found.
        incidents.items.clear()
        jira.statuses["CS-1"] = "To Do"
        watches.save(watch)
        sweep(30)
        assertEquals(IncidentStatus.FIXING, item().status)
        jira.statuses["CS-1"] = "Done"
        factory.states["wf-1"] = WorkflowState(true, "completed", "https://github.com/acme/api/pull/9", 9)
        sweep(45)
        assertEquals(IncidentStatus.IN_REVIEW, item().status)
        assertNull(item().history.firstOrNull { it.note == "left the source" })
    }
}
