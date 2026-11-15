package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WorkItem
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SlotAndPlannerTest {
    @Test
    fun `slot floors now to the interval grid anchored at midnight UTC`() {
        assertEquals("20260101T1015", SlotCalculator.slot(Instant.parse("2026-01-01T10:29:59Z"), 15))
        assertEquals("20260101T1030", SlotCalculator.slot(Instant.parse("2026-01-01T10:30:00Z"), 15))
        assertEquals("20260101T0000", SlotCalculator.slot(Instant.parse("2026-01-01T00:59:00Z"), 60))
    }

    @Test
    fun `dashboard id is read from an id or a URL`() {
        assertEquals("abc-def-ghi", WatchService.dashboardId("abc-def-ghi"))
        assertEquals("abc-def-ghi", WatchService.dashboardId("https://app.datadoghq.eu/dashboard/abc-def-ghi/api-errors?from_ts=1"))
    }

    private val now = Instant.parse("2026-01-01T10:00:00Z")

    private fun incident(
        id: String,
        category: IncidentCategory = IncidentCategory.CODE,
        status: IncidentStatus = IncidentStatus.DETECTED,
        jiraKey: String? = null,
        impact: Double = 1.0,
        critical: Boolean = true,
    ) = WorkItem(
        id = id, watchId = "w", fingerprint = id, service = "api", errorType = "E", pattern = "p", sourceId = "s",
        category = category, critical = critical, impact = impact, status = status, jiraKey = jiraKey,
        firstSeen = now, lastSeen = now, createdAt = now, updatedAt = now,
    )

    private val fix = WatchActions(mode = WatchMode.FIX, jiraProjectKey = "BUG", maxWorkflowsPerSweep = 1, maxWorkflowsPerDay = 5)

    @Test
    fun `FIX mode plans a ticket then a workflow for code incidents, within the cap`() {
        val plan = ActionPlanner.plan(
            listOf(incident("a", impact = 3.0), incident("b", impact = 2.0), incident("c", category = IncidentCategory.INFRA)),
            fix, criticalThisSweep = 3, workflowsStartedToday = 0,
        )
        assertEquals(
            listOf("a" to ActionKind.CREATE_TICKET, "a" to ActionKind.START_WORKFLOW, "b" to ActionKind.CREATE_TICKET, "c" to ActionKind.CREATE_TICKET),
            plan.actions.map { it.incidentId to it.kind },
        )
        assertTrue(plan.notes.any { "workflow cap" in it })
    }

    @Test
    fun `an existing ticket only needs the workflow, a done workflow needs nothing`() {
        val plan = ActionPlanner.plan(
            listOf(
                incident("t", status = IncidentStatus.TICKETED, jiraKey = "BUG-1"),
                incident("f", status = IncidentStatus.FIXING, jiraKey = "BUG-2").copy(workflowId = "wf"),
            ),
            fix, criticalThisSweep = 0, workflowsStartedToday = 0,
        )
        assertEquals(listOf("t" to ActionKind.START_WORKFLOW), plan.actions.map { it.incidentId to it.kind })
    }

    @Test
    fun `storm and ALERT mode plan nothing, the daily cap is honoured`() {
        val incidents = listOf(incident("a"))
        assertTrue(ActionPlanner.plan(incidents, fix.copy(stormThreshold = 2), 3, 0).actions.isEmpty())
        assertTrue(ActionPlanner.plan(incidents, fix.copy(mode = WatchMode.ALERT), 1, 0).actions.isEmpty())
        assertEquals(
            listOf(ActionKind.CREATE_TICKET),
            ActionPlanner.plan(incidents, fix, 1, workflowsStartedToday = 5).actions.map { it.kind },
        )
    }

    @Test
    fun `non critical incidents and TICKET mode without Jira project plan nothing`() {
        assertTrue(ActionPlanner.plan(listOf(incident("a", critical = false)), fix, 0, 0).actions.isEmpty())
        val noJira = ActionPlanner.plan(listOf(incident("a")), WatchActions(mode = WatchMode.TICKET), 1, 0)
        assertTrue(noJira.actions.isEmpty())
        assertTrue(noJira.notes.any { "no Jira project" in it })
    }
}
