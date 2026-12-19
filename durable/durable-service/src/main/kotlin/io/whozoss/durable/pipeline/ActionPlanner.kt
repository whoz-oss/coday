package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.FeedbackRoutePhase
import io.whozoss.durable.domain.FeedbackRoutingMode
import io.whozoss.durable.domain.FeedbackRoutingState
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.FeedbackTask
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.RequiredAction
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WorkItem

/**
 * Decides, in code, what the agent must do this sweep. Derived from the incidents' state, not from
 * the previous sweep: an action left undone by a stalled sweep is planned again by the next one
 * (self-healing), and an action already done (ticket key, workflow id recorded, transition remembered)
 * never is.
 */
object ActionPlanner {
    data class Plan(val actions: List<RequiredAction>, val notes: List<String>)

    /** What the item remembers of a done transition (`WorkItem.appliedTransitions`): its target, normalised. */
    fun transitionKey(target: String): String = target.trim().lowercase()

    /**
     * @param criticalThisSweep critical incidents new or reopened in this sweep (storm detection)
     * @param workflowsStartedToday incidents of the watch that entered FIXING since 00:00 UTC
     */
    fun plan(
        incidents: List<WorkItem>,
        actions: WatchActions,
        criticalThisSweep: Int,
        workflowsStartedToday: Int,
    ): Plan {
        // Asking a ticket's author for what it lacks is not work for the agent nor a workflow: it is neither capped
        // by the workflow budget nor silenced by a storm (an incomplete ticket is never critical).
        val asks = askForInformation(incidents, actions)
        val work = planWork(incidents, actions, criticalThisSweep, workflowsStartedToday)
        return Plan(asks + work.actions + runEvents(incidents, actions) + feedbackRoutes(incidents, actions), work.notes)
    }

    /**
     * The triaged Slack feedback messages to hand over (see [FeedbackRoutingService]), derived from the item's state: a new message of a
     * watch whose routing is not OFF, until its routing ended. A bug waits for the Factory analysis run (lot 3b): not planned. Never capped
     * by the workflow budget nor silenced by a storm: the routing has its own per-day limit.
     */
    private fun feedbackRoutes(incidents: List<WorkItem>, actions: WatchActions): List<RequiredAction> {
        val mode = actions.feedbackRouting.mode
        if (mode == FeedbackRoutingMode.OFF) return emptyList()
        return incidents.filter { item ->
            if (item.sourceKind.profile != TriageProfile.FEEDBACK || item.status != IncidentStatus.DETECTED) return@filter false
            FeedbackState.of(item.attributes)?.let(FeedbackTask::of) ?: return@filter false
            val routing = FeedbackRoutingState.of(item.attributes)
            when {
                routing == null -> true
                mode == FeedbackRoutingMode.ON && routing.phase == FeedbackRoutePhase.SIMULATED -> true
                routing.phase == FeedbackRoutePhase.WAITING_FACTORY -> false
                else -> !routing.phase.final
            }
        }.map { RequiredAction(it.id, ActionKind.ROUTE_FEEDBACK) }
    }

    /**
     * The Slack message of a CI run (GitHub Actions) that reached an event worth telling (see [RunState]): derived from the item's
     * state, so a message Slack refused is planned again and one that went is never planned twice (`runNotified` = `runEvent`).
     * Never anything else: a run gets no ticket, no workflow, no rerun, no cancel.
     *
     * The ONE exception, and only for a Factory execution of a watch that explicitly asked for it (`failureAnalysis`): its FAILURE is planned as
     * [ActionKind.DIAGNOSE_FAILURE] (the architect analysis, whose last step is the Slack summary) instead of the plain NOTIFY. Human waits keep
     * the plain threshold alert, whatever the setting.
     */
    private fun runEvents(incidents: List<WorkItem>, actions: WatchActions): List<RequiredAction> =
        incidents.filter { it.sourceKind.profile == TriageProfile.RUN }.mapNotNull { item ->
            val event = RunState.eventOf(item.attributes)
            if (event.isEmpty() || RunState.notifiedOf(item.attributes) == event) return@mapNotNull null
            val diagnose = item.sourceKind == SourceKind.FACTORY_RUNS && event == FactoryRunState.failedEvent() &&
                actions.failureAnalysis.response != FailureResponse.ALERT_ONLY
            RequiredAction(item.id, if (diagnose) ActionKind.DIAGNOSE_FAILURE else ActionKind.NOTIFY)
        }

    /**
     * What a ticket judged by the readiness analysis gets, derived from the item's state (see [Readiness]): while it is
     * NEEDS_INFO, a Jira comment listing what it lacks (not in mode ALERT, which never writes to Jira) and a Slack
     * message, each once per content hash; a ticket found not to be a bug, one Slack message. The comment and the
     * message are independent: a refused comment is planned again without a second message.
     */
    private fun askForInformation(incidents: List<WorkItem>, actions: WatchActions): List<RequiredAction> {
        val planned = mutableListOf<RequiredAction>()
        for (item in incidents.filter { it.sourceKind.profile == TriageProfile.TICKET || it.sourceKind.profile == TriageProfile.ISSUE }) {
            val hash = Readiness.hashOf(item)
            val notified = item.attributes[Readiness.NOTIFIED_HASH] == hash
            // A Jira comment only for a Jira ticket: a GitHub issue is only reported on Slack (the integration is read-only).
            val commentable = item.sourceKind.profile == TriageProfile.TICKET
            when {
                item.status == IncidentStatus.NEEDS_INFO -> {
                    if (commentable && actions.mode != WatchMode.ALERT && item.jiraKey != null && item.attributes[Readiness.COMMENTED_HASH] != hash) {
                        planned += RequiredAction(item.id, ActionKind.COMMENT_TICKET)
                    }
                    if (!notified) planned += RequiredAction(item.id, ActionKind.NOTIFY)
                }
                item.status == IncidentStatus.MUTED && item.attributes[Readiness.VERDICT] == ReadinessVerdict.NOT_A_BUG.name && !notified ->
                    planned += RequiredAction(item.id, ActionKind.NOTIFY)
                // A GitHub issue that is ready (or new, readiness off) gets this message, once per content hash: in mode ALERT it is the
                // whole outcome, in mode FIX the Factory run (planned below) comes on top.
                item.sourceKind.profile == TriageProfile.ISSUE && item.status == IncidentStatus.DETECTED && item.critical && !notified &&
                    item.attributes[Readiness.ASSIGNMENT_HOLD] != true ->
                    planned += RequiredAction(item.id, ActionKind.NOTIFY)
            }
        }
        return planned
    }

    private fun planWork(
        incidents: List<WorkItem>,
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

        val onStart = actions.ticketTransitions.onStart.clean()
        val onPullRequest = actions.ticketTransitions.onPullRequest.clean()
        val candidates = incidents
            // Never an item of a kind that is alert-only (GitHub Actions): no ticket, no workflow, whatever the mode a stored watch carries.
            // Nor a GitHub issue somebody got assigned to since it was judged (the policy marks it, `critical` alone is sticky).
            .filter {
                it.critical && it.status.open && it.category != IncidentCategory.NOISE && !it.sourceKind.alertOnly &&
                    it.attributes[Readiness.ASSIGNMENT_HOLD] != true
            }
            .sortedByDescending { it.impact }
        val planned = mutableListOf<RequiredAction>()
        var workflowBudget = minOf(actions.maxWorkflowsPerSweep, actions.maxWorkflowsPerDay - workflowsStartedToday)
            .coerceAtLeast(0)

        for (incident in candidates) {
            // A ticket is only ever created for a log incident: a Jira ticket already is one, a GitHub issue never gets a Jira ticket.
            val needsTicket = incident.jiraKey == null && incident.status == IncidentStatus.DETECTED &&
                incident.sourceKind.profile == TriageProfile.LOG
            if (needsTicket) {
                if (actions.jiraProjectKey.isNullOrBlank()) {
                    notes += "no Jira project configured: no ticket for ${incident.id}"
                } else {
                    planned += RequiredAction(incident.id, ActionKind.CREATE_TICKET)
                }
            }
            // What the Factory run is started for: the Jira key, or for a GitHub issue its own key (sent to Factory as `GH-<number>`).
            val hasTicketKey = incident.jiraKey != null ||
                (incident.sourceKind == SourceKind.GITHUB_ISSUES && incident.externalKey != null)
            val wantsWorkflow = actions.mode == WatchMode.FIX &&
                incident.category == IncidentCategory.CODE &&
                incident.workflowId == null &&
                incident.status in setOf(IncidentStatus.DETECTED, IncidentStatus.TICKETED) &&
                (hasTicketKey || needsTicket && !actions.jiraProjectKey.isNullOrBlank())
            if (wantsWorkflow) {
                val sequencing = RunSequencing.gate(incident, incidents)
                if (sequencing.held) {
                    // Sequenced behind another item (or waiting for the user's answer): no start transition, no workflow, and no part of the budget.
                    sequencing.note?.let { notes += it }
                } else if (workflowBudget > 0) {
                    // The ticket is moved first, but the workflow starts whatever happens to the transition: a
                    // Jira workflow that does not offer the transition must not block the run (the failed
                    // transition is planned again from state by the next sweeps, see below).
                    transition(incident, onStart, ticketComesFirst = needsTicket)?.let { planned += it }
                    planned += RequiredAction(incident.id, ActionKind.START_WORKFLOW)
                    workflowBudget--
                } else {
                    notes += "workflow cap reached: ${incident.id} waits for the next sweep"
                }
            } else {
                // Transitions that did not happen with their event: the start one while the workflow runs, the
                // pull request one once the PR is open (planned by the sweep that reconciles the PR).
                val late = when (incident.status) {
                    IncidentStatus.FIXING -> transition(incident, onStart)
                    IncidentStatus.IN_REVIEW -> transition(incident, onPullRequest)
                    else -> null
                }
                late?.let { planned += it }
            }
        }
        return Plan(planned, notes)
    }

    /**
     * The transition to [target] for an item that has a ticket (or whose ticket is created just before in the same
     * ACT) and was not moved there yet, if configured.
     */
    private fun transition(incident: WorkItem, target: String?, ticketComesFirst: Boolean = false): RequiredAction? =
        target?.takeIf { (incident.jiraKey != null || ticketComesFirst) && transitionKey(it) !in incident.appliedTransitions }
            ?.let { RequiredAction(incident.id, ActionKind.TRANSITION_TICKET, target = it) }

    private fun String?.clean(): String? = this?.trim()?.takeIf { it.isNotEmpty() }
}
