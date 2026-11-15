package io.whozoss.durable.web

import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.agentos.ScheduleState
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SweepAudit
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.pipeline.ActionBrief
import io.whozoss.durable.pipeline.SweepRun
import java.time.Instant

/** A sweep as the cockpit shows it: the document plus its computed audit. */
data class SweepView(val sweep: Sweep, val audit: SweepAudit, val judgeCalls: List<JudgeCall>? = null)

data class WatchSummary(
    val watch: Watch,
    val openIncidents: Int,
    val criticalOpen: Int,
    val lastSweep: SweepView?,
    val costTodayUsd: Double,
    /** Next run of the watch's AgentOS ScheduledPrompt, as AgentOS says it; only for an ACTIVE watch AgentOS could be read for. */
    val nextSweepAt: Instant? = null,
    /** Whether the ScheduledPrompt is enabled in AgentOS (null = not read). */
    val scheduleEnabled: Boolean? = null,
)

/**
 * The AgentOS schedule shown with a watch: read only for an ACTIVE watch that has a ScheduledPrompt (a paused one costs
 * no call), and never an error: when AgentOS cannot be read the view simply has no schedule.
 */
internal fun liveSchedule(scheduler: AgentOsScheduler, watch: Watch): ScheduleState? {
    if (watch.status != WatchStatus.ACTIVE || watch.scheduledPromptId == null) return null
    return runCatching { scheduler.schedule(watch) }.getOrNull()
}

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
        fun of(incident: WorkItem) = AgentIncidentAck(incident.id, incident.status.name, incident.jiraKey, incident.workflowId)
    }
}

data class AgentSweepAck(val sweepId: String, val status: String, val missing: List<String>, val error: String?) {
    companion object {
        fun of(sweep: Sweep) = AgentSweepAck(sweep.id, sweep.status.name, sweep.audit.missing, sweep.error)
    }
}
