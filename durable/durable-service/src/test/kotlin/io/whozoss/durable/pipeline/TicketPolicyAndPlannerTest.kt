package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.ReadinessRules
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.TicketTransitions
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.support.FakeJudge
import io.whozoss.durable.support.InMemoryIncidentRepository
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The TICKET profile and the planning of the ticket moves. */
class TicketPolicyAndPlannerTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val scope = JudgeScope("s1")
    private val incidents = InMemoryIncidentRepository()
    private val policy = TicketTriagePolicy(incidents, FakeJudge())

    private val watch = Watch(
        id = "w1", name = "CSM bugs", namespaceId = "ns", createdAt = now, updatedAt = now,
        // Readiness off: this class tests the rules-only profile and the planner (ReadinessSweepTest tests the analysis).
        rules = WatchRules(readiness = ReadinessRules(enabled = false)),
        actions = WatchActions(
            mode = WatchMode.FIX,
            ticketTransitions = TicketTransitions(onStart = "In Progress", onPullRequest = "Technical Review"),
        ),
    )

    private fun candidate(key: String = "CS-1", status: String? = null) = Candidate(
        fingerprint = "jira:$key", sourceId = "s", sourceKind = SourceKind.JIRA, title = "[$key] Export fails",
        count = 1, firstSeen = now, lastSeen = now, externalKey = key,
        attributes = status?.let { mapOf("status" to it) } ?: emptyMap(),
    )

    private fun item(
        status: IncidentStatus = IncidentStatus.TICKETED,
        workflowId: String? = null,
        applied: List<String> = emptyList(),
        key: String? = "CS-1",
    ) = WorkItem(
        id = "i-$status", watchId = "w1", fingerprint = "jira:CS-1", sourceKind = SourceKind.JIRA, sourceId = "s",
        category = IncidentCategory.CODE, critical = true, status = status, jiraKey = key, workflowId = workflowId,
        appliedTransitions = applied, firstSeen = now, lastSeen = now, createdAt = now, updatedAt = now,
    )

    // ---------------------------------------------------------------------------------------------
    // TICKET policy
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `every ticket is critical and CODE by the rules alone, no score, no verdict`() {
        val gated = policy.gate(listOf(candidate("CS-1"), candidate("CS-2")), watch, scope)

        assertEquals(2, gated.size)
        assertTrue(gated.all { it.critical && it.category == IncidentCategory.CODE && it.criticality == null })
        val outcome = policy.triage(gated.first(), null, scope, now)
        assertEquals(IncidentCategory.CODE, outcome.category)
        assertTrue(outcome.verdicts.isEmpty())
    }

    @Test
    fun `rules statuses keep only the tickets in those statuses, whatever the case, and leave a known one alone`() {
        val ready = watch.copy(rules = watch.rules.copy(statuses = listOf("READY")))
        incidents.save(item(IncidentStatus.FIXING, workflowId = "wf"))

        val gated = policy.gate(
            listOf(candidate("CS-1", "In Progress"), candidate("CS-2", "Ready"), candidate("CS-3", "In Progress")),
            ready, scope,
        )

        // CS-3: not watched and unknown, dropped. CS-1: known, held (not critical, nothing to do). CS-2: taken.
        assertEquals(listOf("CS-1", "CS-2"), gated.map { it.externalKey })
        assertFalse(gated.first().critical)
        assertTrue(gated.last().critical)
        // A watch with no statuses, or the log default it may carry, filters nothing.
        assertEquals(3, policy.gate(listOf(candidate("CS-1", "A"), candidate("CS-2", "B"), candidate("CS-3")), watch, scope).size)
        assertEquals(2, policy.gate(listOf(candidate("CS-4", "A"), candidate("CS-5", "B")), watch.copy(rules = WatchRules(readiness = ReadinessRules(enabled = false))), scope).size)
    }

    @Test
    fun `a baseline watch that names statuses does not baseline the tickets in them`() {
        val baseline = watch.copy(rules = watch.rules.copy(baseline = true))
        assertTrue(policy.gate(listOf(candidate()), baseline, scope).single().baseline)

        val ready = baseline.copy(rules = baseline.rules.copy(statuses = listOf("Ready")))
        val gated = policy.gate(listOf(candidate(status = "Ready")), ready, scope).single()
        assertFalse(gated.baseline)
        assertTrue(gated.critical)
    }

    @Test
    fun `a baseline ticket is CODE like every ticket, never untriaged, before and after it is recorded`() {
        val baseline = watch.copy(rules = watch.rules.copy(baseline = true))

        val gated = policy.gate(listOf(candidate()), baseline, scope).single()
        assertTrue(gated.baseline)
        assertEquals(IncidentCategory.CODE, gated.category)
        val recorded = policy.triage(gated, null, scope, now)
        assertEquals(IncidentStatus.BASELINE, recorded.status)
        assertEquals(IncidentCategory.CODE, recorded.category)

        // Known as BASELINE and still not ready: held, and still CODE.
        val known = item(IncidentStatus.BASELINE)
        incidents.save(known)
        val held = policy.gate(listOf(candidate(status = "To Do")), baseline, scope).single()
        assertFalse(held.critical)
        assertEquals(IncidentCategory.CODE, policy.triage(held, known, scope, now).category)
    }

    @Test
    fun `a ticket a human put in Ready goes to the workflow without asking the readiness judge`() {
        val judge = FakeJudge().also { it.readinessAnswer = { ReadinessAnswer(ReadinessVerdict.INCOMPLETE, listOf("reproduction"), "no steps") } }
        val judged = TicketTriagePolicy(incidents, judge)
        val withReadiness = watch.copy(rules = WatchRules(readiness = ReadinessRules(enabled = true)))

        val ready = judged.gate(listOf(candidate("CS-1", "Ready for Dev"), candidate("CS-2", "ready")), withReadiness, scope)
        assertTrue(ready.all { it.critical && it.category == IncidentCategory.CODE && it.readiness == null })
        assertTrue(judge.readinessAsked.isEmpty())

        // Another status is still judged; a ticket waiting for information is released once it is Ready.
        assertTrue(judged.gate(listOf(candidate("CS-3", "To Do")), withReadiness, scope).single().readiness != null)
        incidents.save(item(IncidentStatus.NEEDS_INFO, key = "CS-1").copy(critical = false))
        val released = judged.gate(listOf(candidate("CS-1", "Ready")), withReadiness, scope).single()
        assertTrue(released.critical)
        assertEquals(IncidentStatus.TICKETED, judged.triage(released, incidents.findByFingerprint("w1", "jira:CS-1"), scope, now).status)
    }

    @Test
    fun `dedupe is the exact fingerprint only, a muted or resolved ticket is never reopened`() {
        val known = item(IncidentStatus.RESOLVED)
        incidents.save(known)

        val outcome = policy.dedupe(listOf(candidate("CS-1"), candidate("CS-2")), watch, scope)

        val (same, fresh) = outcome.candidates
        assertEquals(known.id, same.incidentId)
        assertFalse(same.isNew)
        assertFalse(same.reopened)
        assertNull(fresh.incidentId)
        assertTrue(fresh.isNew)
        assertEquals(0, outcome.duplicates)
    }

    @Test
    fun `a ticket that left the source stops being followed unless a workflow runs for it`() {
        val muted = policy.gone(item(IncidentStatus.TICKETED), watch, now)
        assertEquals(IncidentStatus.MUTED, muted!!.status)
        assertEquals("left the source", muted.history.last().note)
        assertEquals(IncidentStatus.MUTED, policy.gone(item(IncidentStatus.DETECTED), watch, now)!!.status)

        // A workflow runs: still reconciled, never cancelled.
        assertNull(policy.gone(item(IncidentStatus.FIXING, workflowId = "wf-1"), watch, now))
        assertNull(policy.gone(item(IncidentStatus.BLOCKED, workflowId = "wf-1"), watch, now))
        // Moved by us, workflow still to start.
        assertNull(policy.gone(item(IncidentStatus.TICKETED, applied = listOf("in progress")), watch, now))
    }

    @Test
    fun `a ticket in review that left the source is done only once its pull request move is`() {
        assertNull(policy.gone(item(IncidentStatus.IN_REVIEW, workflowId = "wf-1"), watch, now))
        val done = policy.gone(item(IncidentStatus.IN_REVIEW, workflowId = "wf-1", applied = listOf("technical review")), watch, now)
        assertEquals(IncidentStatus.RESOLVED, done!!.status)
        val unconfigured = watch.copy(actions = watch.actions.copy(ticketTransitions = TicketTransitions()))
        assertEquals(IncidentStatus.RESOLVED, policy.gone(item(IncidentStatus.IN_REVIEW, workflowId = "wf-1"), unconfigured, now)!!.status)
    }

    // ---------------------------------------------------------------------------------------------
    // Planner
    // ---------------------------------------------------------------------------------------------

    private fun plan(items: List<WorkItem>, actions: WatchActions = watch.actions) =
        ActionPlanner.plan(items, actions, criticalThisSweep = 0, workflowsStartedToday = 0)

    @Test
    fun `the start transition comes first, then the workflow, and never a ticket creation`() {
        val actions = plan(listOf(item())).actions

        assertEquals(listOf(ActionKind.TRANSITION_TICKET, ActionKind.START_WORKFLOW), actions.map { it.kind })
        assertEquals("In Progress", actions.first().target)
        assertNull(actions.last().target)
    }

    @Test
    fun `without configured transitions only the workflow is planned, as before`() {
        val bare = watch.actions.copy(ticketTransitions = TicketTransitions())
        assertEquals(listOf(ActionKind.START_WORKFLOW), plan(listOf(item()), bare).actions.map { it.kind })
    }

    @Test
    fun `a transition already applied is not planned again, whatever its case`() {
        val applied = item(applied = listOf(ActionPlanner.transitionKey(" in PROGRESS ")))
        assertEquals(listOf(ActionKind.START_WORKFLOW), plan(listOf(applied)).actions.map { it.kind })
    }

    @Test
    fun `a start transition that failed is planned again while the workflow runs, the PR one once the PR is open`() {
        val running = item(IncidentStatus.FIXING, workflowId = "wf-1")
        val late = plan(listOf(running)).actions.single()
        assertEquals(ActionKind.TRANSITION_TICKET, late.kind)
        assertEquals("In Progress", late.target)

        val review = item(IncidentStatus.IN_REVIEW, workflowId = "wf-1", applied = listOf("in progress"))
        val pr = plan(listOf(review)).actions.single()
        assertEquals("Technical Review", pr.target)

        val moved = item(IncidentStatus.IN_REVIEW, workflowId = "wf-1", applied = listOf("in progress", "technical review"))
        assertTrue(plan(listOf(moved)).actions.isEmpty())
    }

    @Test
    fun `ALERT mode only notifies, the workflow cap does not hide the move of a ticket already running`() {
        assertTrue(plan(listOf(item()), watch.actions.copy(mode = WatchMode.ALERT)).actions.isEmpty())

        val capped = watch.actions.copy(maxWorkflowsPerSweep = 0)
        val result = plan(listOf(item(), item(IncidentStatus.IN_REVIEW, workflowId = "w").copy(id = "other")), capped)
        assertTrue(result.actions.none { it.kind == ActionKind.START_WORKFLOW })
        assertNotNull(result.notes.singleOrNull { "workflow cap" in it })
        assertEquals(listOf("Technical Review"), result.actions.map { it.target })
    }

    // ---------------------------------------------------------------------------------------------
    // Planner: tickets waiting for information, tickets that are not bugs
    // ---------------------------------------------------------------------------------------------

    private fun waiting(
        hash: String = "h1",
        extra: Map<String, Any?> = emptyMap(),
        status: IncidentStatus = IncidentStatus.NEEDS_INFO,
        critical: Boolean = false,
    ) = item(status).copy(
        critical = critical,
        attributes = mapOf(Readiness.READINESS_HASH to hash, Readiness.VERDICT to "INCOMPLETE", Readiness.MISSING to listOf("reproduction")) + extra,
    )

    @Test
    fun `an incomplete ticket gets one Jira comment and one Slack message, never a workflow, even flagged critical`() {
        val actions = plan(listOf(waiting(critical = true))).actions

        assertEquals(listOf(ActionKind.COMMENT_TICKET, ActionKind.NOTIFY), actions.map { it.kind })
        assertTrue(actions.none { it.kind == ActionKind.START_WORKFLOW || it.kind == ActionKind.TRANSITION_TICKET })
        assertTrue(actions.all { it.kind.performedInCode })
    }

    @Test
    fun `what was done for a content hash is never planned again, a new hash asks again`() {
        val done = waiting(extra = mapOf(Readiness.COMMENTED_HASH to "h1", Readiness.NOTIFIED_HASH to "h1"))
        assertTrue(plan(listOf(done)).actions.isEmpty())

        // The comment alone is missing (Jira refused it): only the comment is planned again, not a second Slack message.
        val refused = waiting(extra = mapOf(Readiness.NOTIFIED_HASH to "h1"))
        assertEquals(listOf(ActionKind.COMMENT_TICKET), plan(listOf(refused)).actions.map { it.kind })

        // The ticket was completed but is still incomplete on another point: new hash, new comment and message.
        val again = waiting(hash = "h2", extra = mapOf(Readiness.COMMENTED_HASH to "h1", Readiness.NOTIFIED_HASH to "h1"))
        assertEquals(listOf(ActionKind.COMMENT_TICKET, ActionKind.NOTIFY), plan(listOf(again)).actions.map { it.kind })
    }

    @Test
    fun `mode ALERT never writes to Jira but still tells Slack, a ticket that is not a bug is told once`() {
        val alert = watch.actions.copy(mode = WatchMode.ALERT)
        assertEquals(listOf(ActionKind.NOTIFY), plan(listOf(waiting()), alert).actions.map { it.kind })

        val notABug = waiting(status = IncidentStatus.MUTED, extra = mapOf(Readiness.VERDICT to "NOT_A_BUG"))
        assertEquals(listOf(ActionKind.NOTIFY), plan(listOf(notABug)).actions.map { it.kind })
        val told = notABug.copy(attributes = notABug.attributes + (Readiness.NOTIFIED_HASH to "h1"))
        assertTrue(plan(listOf(told)).actions.isEmpty())

        // A ticket muted by hand (no verdict) is nobody's business.
        assertTrue(plan(listOf(item(IncidentStatus.MUTED))).actions.isEmpty())
        // A baseline ticket is never planned.
        assertTrue(plan(listOf(item(IncidentStatus.BASELINE))).actions.isEmpty())
    }

    @Test
    fun `an incomplete ticket that left the source is no longer followed, the ones waiting stay open`() {
        assertTrue(IncidentStatus.NEEDS_INFO.open)
        assertFalse(IncidentStatus.BASELINE.open)
        assertEquals(IncidentStatus.MUTED, policy.gone(waiting(), watch, now)!!.status)
    }
}
