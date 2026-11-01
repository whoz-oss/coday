package io.whozoss.durable.web

import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SweepAudit
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.pipeline.ActionBrief
import io.whozoss.durable.pipeline.SweepRun

/** A sweep as the cockpit shows it: the document plus its computed audit. */
data class SweepView(val sweep: Sweep, val audit: SweepAudit, val judgeCalls: List<JudgeCall>? = null)

data class WatchSummary(
    val watch: Watch,
    val openIncidents: Int,
    val criticalOpen: Int,
    val lastSweep: SweepView?,
    val costTodayUsd: Double,
)

data class CategoryBreakdown(
    val byCategory: Map<String, Int>,
    val byStatus: Map<String, Int>,
    val byService: Map<String, Int>,
    val critical: Int,
    val total: Int,
)

/** run_log_sweep answer, kept small: it lands in the agent's context. */
data class AgentSweepRun(
    val sweepId: String,
    val slot: String,
    val status: String,
    val alreadySwept: Boolean,
    val message: String,
    val summary: String?,
    val actions: List<ActionBrief>,
) {
    companion object {
        fun of(run: SweepRun) = AgentSweepRun(
            sweepId = run.sweep.id,
            slot = run.sweep.slot,
            status = run.sweep.status.name,
            alreadySwept = run.alreadySwept,
            message = run.message,
            summary = run.sweep.summary,
            actions = run.actions,
        )
    }
}

data class AgentIncidentAck(val incidentId: String, val status: String, val jiraKey: String?, val workflowId: String?) {
    companion object {
        fun of(incident: Incident) = AgentIncidentAck(incident.id, incident.status.name, incident.jiraKey, incident.workflowId)
    }
}

data class AgentSweepAck(val sweepId: String, val status: String, val missing: List<String>, val error: String?) {
    companion object {
        fun of(sweep: Sweep) = AgentSweepAck(sweep.id, sweep.status.name, sweep.audit.missing, sweep.error)
    }
}
