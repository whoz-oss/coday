package io.whozoss.durable.pipeline

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.ReadinessRules
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.SourceKind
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
import io.whozoss.durable.jira.JiraAdapter
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeFactory
import io.whozoss.durable.support.FakeJira
import io.whozoss.durable.support.FakeJudge
import io.whozoss.durable.support.InMemoryCheckpointRepository
import io.whozoss.durable.support.InMemoryIncidentRepository
import io.whozoss.durable.support.InMemoryJudgeLedger
import io.whozoss.durable.support.InMemorySweepRepository
import io.whozoss.durable.support.InMemoryWatchRepository
import io.whozoss.durable.support.MutableClock
import io.whozoss.durable.support.RecordingNotifier
import io.whozoss.durable.tracker.JiraResult
import io.whozoss.durable.tracker.JiraTickets
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The readiness analysis of Jira tickets, end to end on fakes: READY / INCOMPLETE / NOT_A_BUG, re-judging only when the
 * content of the ticket changes (never because our own comment moved Jira's `updated`), one comment and one Slack message
 * per content hash, the baseline of a new watch, and a watch without readiness behaving as before.
 */
class ReadinessSweepTest {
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
        TriagePolicies(listOf(TicketTriagePolicy(incidents, judge))),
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
        actions = WatchActions(mode = WatchMode.FIX, slackChannel = "#csm", notifyUser = "U123"),
        status = WatchStatus.ACTIVE, createdAt = start, updatedAt = start,
    )

    private val incomplete = ReadinessAnswer(ReadinessVerdict.INCOMPLETE, listOf("reproduction"), "no steps")
    private val ready = ReadinessAnswer(ReadinessVerdict.READY, emptyList(), "all there")

    private fun sweep(minutes: Long): SweepRun {
        clock.now = start.plus(Duration.ofMinutes(minutes))
        return service.run("w1", SweepTrigger.AGENT)
    }

    private fun item(key: String = "CS-1") = incidents.items.values.single { it.externalKey == key }

    private fun told(text: String) = notifier.messages.count { text in it.second }

    @Test
    fun `an incomplete ticket is asked once, not re-judged after our own comment, asked again for a new gap, and starts once complete`() {
        watches.save(watch)
        judge.readinessAnswer = { incomplete }

        // --- sweep 1: judged INCOMPLETE -> NEEDS_INFO, one Jira comment, one Slack message, no workflow ---------------
        val first = sweep(0)
        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        assertEquals(listOf(ActionKind.COMMENT_TICKET, ActionKind.NOTIFY), first.sweep.actions.map { it.kind })
        val waiting = item()
        assertEquals(IncidentStatus.NEEDS_INFO, waiting.status)
        assertFalse(waiting.critical)
        assertEquals(listOf("reproduction"), waiting.attributes[Readiness.MISSING])
        val firstHash = waiting.attributes[Readiness.CONTENT_HASH] as String
        assertEquals(firstHash, waiting.attributes[Readiness.READINESS_HASH])
        assertEquals(firstHash, waiting.attributes[Readiness.COMMENTED_HASH])
        assertEquals(firstHash, waiting.attributes[Readiness.NOTIFIED_HASH])
        val verdict = waiting.verdicts.single()
        assertEquals("readiness", verdict.command)
        assertEquals("INCOMPLETE", verdict.value)
        assertTrue("missing: reproduction" in verdict.reason!!)

        val (key, text) = jira.comments.single()
        assertEquals("CS-1", key)
        assertTrue(text.startsWith("Bonjour") && "étapes de reproduction" in text && text.endsWith("coday-durable"), text)
        val slack = notifier.messages.single().second
        assertTrue("CS-1 incomplet: manque" in slack && "<@U123>" in slack, slack)
        assertTrue(factory.starts.isEmpty())
        assertEquals(1, judge.readinessAsked.size)

        // --- sweep 2: our comment moved Jira's `updated`; the content did not change: no judge call, nothing sent ----
        assertNotNull(jira.updatedAt["CS-1"])
        val second = sweep(15)
        assertEquals(SweepStatus.COMPLETED, second.sweep.status)
        assertTrue(second.sweep.actions.isEmpty())
        assertEquals(1, judge.readinessAsked.size)
        assertEquals(1, jira.comments.size)
        assertEquals(1, notifier.messages.size)
        assertEquals(IncidentStatus.NEEDS_INFO, item().status)

        // --- sweep 3: the description changed but is still incomplete: new hash, a new comment and a new message ------
        jira.descriptions["CS-1"] = "Export is still broken, no idea since when"
        val third = sweep(30)
        assertEquals(SweepStatus.COMPLETED, third.sweep.status)
        assertEquals(2, judge.readinessAsked.size)
        assertEquals(2, jira.comments.size)
        assertEquals(2, told("CS-1 incomplet"))
        val again = item()
        assertEquals(IncidentStatus.NEEDS_INFO, again.status)
        assertNotEquals(firstHash, again.attributes[Readiness.CONTENT_HASH])
        assertEquals(again.attributes[Readiness.CONTENT_HASH], again.attributes[Readiness.COMMENTED_HASH])

        // --- sweep 4: completed -> READY: back to TICKETED, workflow started, Slack tells like for a new ticket ------
        jira.descriptions["CS-1"] = "Click Export on the Orders page: HTTP 500 since 2026-01-01, tenant acme"
        judge.readinessAnswer = { ready }
        val fourth = sweep(45)
        assertEquals(SweepStatus.COMPLETED, fourth.sweep.status)
        assertEquals(listOf(ActionKind.START_WORKFLOW), fourth.sweep.actions.map { it.kind })
        assertEquals(3, judge.readinessAsked.size)
        val started = item()
        assertEquals(IncidentStatus.FIXING, started.status)
        assertTrue(started.critical)
        assertEquals("wf-1", started.workflowId)
        assertEquals(listOf(Triple("bug-fix", "CS-1", "durable-jira:CS-1-0")), factory.starts)
        assertTrue(started.history.any { it.note == TicketTriagePolicy.COMPLETED_NOTE })
        assertEquals(1, told("1 critical incident"))
        assertEquals(2, jira.comments.size)

        // --- sweep 5: running, nothing more to ask, judge, or send --------------------------------------------------
        val fifth = sweep(60)
        assertTrue(fifth.sweep.actions.isEmpty())
        assertEquals(3, judge.readinessAsked.size)
        assertEquals(1, factory.starts.size)
        assertEquals(1, told("1 critical incident"))
    }

    @Test
    fun `a comment Jira refuses is planned again without a second Slack message`() {
        watches.save(watch)
        judge.readinessAnswer = { incomplete }
        jira.commentFailure = JiraResult.Failure("HTTP_CLIENT_ERROR", "HTTP 403: refused")

        val first = sweep(0)

        assertEquals(SweepStatus.STALLED, first.sweep.status)
        assertTrue("could not comment CS-1" in first.sweep.error!!, first.sweep.error)
        assertTrue(jira.comments.isEmpty())
        val stalled = item()
        assertNull(stalled.attributes[Readiness.COMMENTED_HASH])
        assertNotNull(stalled.attributes[Readiness.NOTIFIED_HASH])
        assertEquals(1, told("CS-1 incomplet"))

        jira.commentFailure = null
        val next = sweep(15)

        assertEquals(SweepStatus.COMPLETED, next.sweep.status)
        assertEquals(listOf(ActionKind.COMMENT_TICKET), next.sweep.actions.map { it.kind })
        assertEquals(1, jira.comments.size)
        assertEquals(1, told("CS-1 incomplet"))
        assertEquals(1, judge.readinessAsked.size)
    }

    @Test
    fun `a ticket that is not a bug is muted with its reason, Slack is told once and it is never judged again`() {
        watches.save(watch)
        judge.readinessAnswer = { ReadinessAnswer(ReadinessVerdict.NOT_A_BUG, emptyList(), "feature request") }

        val first = sweep(0)

        assertEquals(listOf(ActionKind.NOTIFY), first.sweep.actions.map { it.kind })
        val muted = item()
        assertEquals(IncidentStatus.MUTED, muted.status)
        assertEquals("not a bug: feature request", muted.history.last().note)
        assertTrue(jira.comments.isEmpty())
        assertTrue(factory.starts.isEmpty())
        val slack = notifier.messages.single().second
        assertTrue("pas un bug" in slack && "feature request" in slack && "<@U123>" in slack, slack)

        val second = sweep(15)
        assertTrue(second.sweep.actions.isEmpty())
        assertEquals(1, judge.readinessAsked.size)
        assertEquals(1, notifier.messages.size)
        assertEquals(IncidentStatus.MUTED, item().status)
    }

    @Test
    fun `a ready ticket starts its workflow as before, judged once`() {
        watches.save(watch)

        val first = sweep(0)

        assertEquals(listOf(ActionKind.START_WORKFLOW), first.sweep.actions.map { it.kind })
        val started = item()
        assertEquals(IncidentStatus.FIXING, started.status)
        assertEquals("READY", started.verdicts.single().value)
        assertEquals(1, told("1 critical incident"))
        assertEquals(1, judge.readinessAsked.size)

        sweep(15)
        assertEquals(1, judge.readinessAsked.size)
        assertEquals(1, factory.starts.size)
    }

    @Test
    fun `with readiness disabled the judge is never asked and every ticket starts, as before`() {
        watches.save(watch.copy(rules = WatchRules(readiness = ReadinessRules(enabled = false))))
        judge.readinessAnswer = { incomplete }

        val first = sweep(0)

        assertEquals(listOf(ActionKind.START_WORKFLOW), first.sweep.actions.map { it.kind })
        assertTrue(judge.readinessAsked.isEmpty())
        assertEquals(IncidentStatus.FIXING, item().status)
        assertTrue(item().verdicts.isEmpty())
    }

    @Test
    fun `a baseline watch records the tickets of its first sweep and treats only the ones that come after`() {
        watches.save(watch.copy(rules = WatchRules(baseline = true)))

        val first = sweep(0)

        assertEquals(SweepStatus.COMPLETED, first.sweep.status)
        assertTrue(first.sweep.actions.isEmpty())
        val old = item("CS-1")
        assertEquals(IncidentStatus.BASELINE, old.status)
        assertTrue(old.history.first().note!!.startsWith("baseline"))
        assertTrue(judge.readinessAsked.isEmpty())
        assertTrue(factory.starts.isEmpty())
        assertTrue(notifier.messages.isEmpty())

        // A ticket that appears afterwards is processed normally; the baseline one is neither judged nor planned.
        jira.statuses["CS-2"] = "To Do"
        val second = sweep(15)

        assertEquals(listOf(ActionKind.START_WORKFLOW), second.sweep.actions.map { it.kind })
        assertEquals(IncidentStatus.BASELINE, item("CS-1").status)
        assertEquals(IncidentStatus.FIXING, item("CS-2").status)
        assertEquals(listOf("CS-2"), judge.readinessAsked.map { it.externalKey })
        assertEquals(listOf("CS-2"), factory.starts.map { it.second })

        // A baseline ticket that leaves the source just stays BASELINE.
        jira.statuses["CS-1"] = "Done"
        sweep(30)
        assertEquals(IncidentStatus.BASELINE, item("CS-1").status)
    }

    @Test
    fun `a watch whose baseline was never set treats its first tickets, as before`() {
        watches.save(watch)

        sweep(0)

        assertEquals(IncidentStatus.FIXING, item().status)
    }

    @Test
    fun `a baseline ticket reopened in the cockpit is planned by the next sweep`() {
        watches.save(watch.copy(rules = WatchRules(baseline = true)))
        sweep(0)
        assertEquals(IncidentStatus.BASELINE, item().status)

        // What `POST /incidents/{id}/reopen` does.
        incidents.save(item().withStatus(IncidentStatus.DETECTED, clock.now, "reopened from the cockpit"))
        val next = sweep(15)

        assertEquals(listOf(ActionKind.START_WORKFLOW), next.sweep.actions.map { it.kind })
        val started = item()
        assertEquals(IncidentStatus.FIXING, started.status)
        assertTrue(started.critical)
        assertEquals(listOf("CS-1"), factory.starts.map { it.second })
    }

    @Test
    fun `a Ready ticket is never held back by the baseline, on the first sweep nor after it was recorded as baseline`() {
        // First sweep of a baseline watch: the Ready ticket is taken at once, the other one is the backlog.
        jira.statuses["CS-1"] = "To Do"
        jira.statuses["CS-2"] = "Ready for Development"
        watches.save(watch.copy(rules = WatchRules(baseline = true, readiness = ReadinessRules(enabled = false))))

        val first = sweep(0)

        assertEquals(listOf(ActionKind.START_WORKFLOW), first.sweep.actions.map { it.kind })
        assertEquals(IncidentStatus.BASELINE, item("CS-1").status)
        assertEquals(IncidentStatus.FIXING, item("CS-2").status)
        assertEquals(listOf("CS-2"), factory.starts.map { it.second })

        // The baseline ticket is put in Ready later (it was recorded before): it leaves BASELINE and starts, once.
        jira.statuses["CS-1"] = "Ready"
        val second = sweep(15)

        assertEquals(listOf(ActionKind.START_WORKFLOW), second.sweep.actions.map { it.kind })
        val healed = item("CS-1")
        assertEquals(IncidentStatus.FIXING, healed.status)
        assertTrue(healed.critical)
        assertTrue(healed.history.any { it.note == TicketTriagePolicy.TRIAGED_NOTE })
        assertEquals(listOf("CS-2", "CS-1"), factory.starts.map { it.second })
        sweep(30)
        assertEquals(2, factory.starts.size)
        assertEquals(2, told("1 critical incident"))
    }

    @Test
    fun `the Ready statuses are recognised in French and in their long forms, not the ones after the development`() {
        val policy = TicketTriagePolicy(incidents, judge)
        val noReadiness = watch.copy(rules = WatchRules(readiness = ReadinessRules(enabled = false)))
        val scope = io.whozoss.durable.judge.JudgeScope("s")
        fun humanTriaged(status: String) = policy.gate(
            listOf(
                Candidate(
                    "jira:X-1", "s", sourceKind = SourceKind.JIRA, count = 1, firstSeen = start, lastSeen = start,
                    externalKey = "X-1", attributes = mapOf("status" to status),
                ),
            ),
            noReadiness, scope,
        ).single().gateReason!!.contains("triaged by a human")

        listOf("Ready", "READY FOR DEV", "Ready for Development", "Ready to dev", "Prêt", "Pret", "Ready for sprint").forEach {
            assertTrue(humanTriaged(it), it)
        }
        listOf("To Do", "Ready for review", "Ready for QA", "Ready to deploy", "Done").forEach { assertFalse(humanTriaged(it), it) }
    }

    @Test
    fun `a watch on the Ready status takes the Ready tickets at once, without baseline nor judge, and ignores the others`() {
        jira.statuses["CS-1"] = "In Progress"
        jira.statuses["CS-2"] = "Ready"
        judge.readinessAnswer = { incomplete }
        watches.save(watch.copy(rules = WatchRules(baseline = true, statuses = listOf("Ready"))))

        val first = sweep(0)

        assertEquals(listOf(ActionKind.START_WORKFLOW), first.sweep.actions.map { it.kind })
        assertEquals(1, incidents.items.size)
        assertEquals(IncidentStatus.FIXING, item("CS-2").status)
        assertTrue(judge.readinessAsked.isEmpty())
        assertEquals(listOf("CS-2"), factory.starts.map { it.second })

        // The ticket moves to a status the watch does not keep (our own transition, for instance): it stays as it is.
        jira.statuses["CS-2"] = "In Progress"
        sweep(15)
        assertEquals(IncidentStatus.FIXING, item("CS-2").status)
        assertEquals(1, factory.starts.size)
    }
}
