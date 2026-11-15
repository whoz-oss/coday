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
