package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.RequiredAction
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode

/**
 * Decides, in code, what the agent must do this sweep. Derived from the incidents' state, not from
 * the previous sweep: an action left undone by a stalled sweep is planned again by the next one
 * (self-healing), and an action already done (ticket key, workflow id recorded) never is.
 */
object ActionPlanner {
    data class Plan(val actions: List<RequiredAction>, val notes: List<String>)

    /**
     * @param criticalThisSweep critical incidents new or reopened in this sweep (storm detection)
     * @param workflowsStartedToday incidents of the watch that entered FIXING since 00:00 UTC
     */
    fun plan(
        incidents: List<Incident>,
        actions: WatchActions,
        criticalThisSweep: Int,
        workflowsStartedToday: Int,
    ): Plan {
        val notes = mutableListOf<String>()
        if (actions.mode == WatchMode.ALERT) return Plan(emptyList(), listOf("mode ALERT: Slack only"))
        if (criticalThisSweep > actions.stormThreshold) {
            return Plan(
                emptyList(),
                listOf("storm: $criticalThisSweep critical incidents > ${actions.stormThreshold}, alert only"),
            )
        }

        val candidates = incidents
            .filter { it.critical && it.status.open && it.category != IncidentCategory.NOISE }
            .sortedByDescending { it.impact }
        val planned = mutableListOf<RequiredAction>()
        var workflowBudget = minOf(actions.maxWorkflowsPerSweep, actions.maxWorkflowsPerDay - workflowsStartedToday)
            .coerceAtLeast(0)

        for (incident in candidates) {
            val needsTicket = incident.jiraKey == null && incident.status == IncidentStatus.DETECTED
            if (needsTicket) {
                if (actions.jiraProjectKey.isNullOrBlank()) {
                    notes += "no Jira project configured: no ticket for ${incident.id}"
                } else {
                    planned += RequiredAction(incident.id, ActionKind.CREATE_TICKET)
                }
            }
            val wantsWorkflow = actions.mode == WatchMode.FIX &&
                incident.category == IncidentCategory.CODE &&
                incident.workflowId == null &&
                incident.status in setOf(IncidentStatus.DETECTED, IncidentStatus.TICKETED) &&
                (incident.jiraKey != null || needsTicket && !actions.jiraProjectKey.isNullOrBlank())
            if (wantsWorkflow) {
                if (workflowBudget > 0) {
                    planned += RequiredAction(incident.id, ActionKind.START_WORKFLOW)
                    workflowBudget--
                } else {
                    notes += "workflow cap reached: ${incident.id} waits for the next sweep"
                }
            }
        }
        return Plan(planned, notes)
    }
}
