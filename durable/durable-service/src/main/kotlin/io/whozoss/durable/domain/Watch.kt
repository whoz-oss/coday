package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.DayOfWeek
import java.time.Instant

/** Whether a watch's ScheduledPrompt fires. */
enum class WatchStatus { ACTIVE, PAUSED }

/** What a watch does with a critical incident. */
enum class WatchMode {
    /** Slack alert only. */
    ALERT,

    /** Slack alert + Jira ticket (created by the agent). */
    TICKET,

    /** Slack alert + Jira ticket + Factory bug-fix workflow for code-fixable incidents. */
    FIX,
}

/**
 * A surveillance: one Datadog dashboard whose log widgets are the sources, swept on an interval.
 *
 * The schedule lives in AgentOS (one ScheduledPrompt per watch, [scheduledPromptId]); coday-durable
 * only creates, updates, enables and disables it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Watch(
    val id: String,
    val name: String,
    val namespaceId: String,
    /** Identity of the creator, forwarded to AgentOS in `auth` mode. */
    val owner: String? = null,
    val dashboard: DashboardTarget,
    val sources: List<LogSource> = emptyList(),
    val schedule: WatchSchedule = WatchSchedule(),
    val rules: WatchRules = WatchRules(),
    val actions: WatchActions = WatchActions(),
    val status: WatchStatus = WatchStatus.PAUSED,
    val scheduledPromptId: String? = null,
    /** Overrides `durable.agentos.agent-config-id` for this watch. */
    val agentConfigId: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    val lastSweepAt: Instant? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class DashboardTarget(
    val dashboardId: String,
    val title: String? = null,
    val url: String? = null,
)

/** One log query of the dashboard (a widget, or one query of a multi-query widget). */
@JsonIgnoreProperties(ignoreUnknown = true)
data class LogSource(
    val id: String,
    val widgetId: String,
    val title: String,
    val query: String,
    val enabled: Boolean = true,
    /** Upper bound of the last window read; the next sweep reads from here. */
    val cursor: Instant? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchSchedule(
    val everyMinutes: Int = 15,
    /** Empty = every day. */
    val days: List<DayOfWeek> = emptyList(),
)

/** Deterministic rules applied before the judge sees anything. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchRules(
    /** A group needs at least this many occurrences in the window... */
    val minOccurrences: Int = 5,
    /** ...unless its service is critical, where one occurrence is enough. */
    val criticalServices: List<String> = emptyList(),
    /** Log statuses considered at all. */
    val statuses: List<String> = listOf("error", "critical", "alert", "emergency"),
    /** Regexes on the normalized message: matching groups are dropped as noise. */
    val ignorePatterns: List<String> = emptyList(),
    /** Judge criticality score (0..1) from which an incident is critical. */
    val criticalScore: Double = 0.7,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchActions(
    val mode: WatchMode = WatchMode.ALERT,
    val jiraProjectKey: String? = null,
    val slackChannel: String? = null,
    /** Factory workflow type started for code-fixable incidents. */
    val workflowType: String = "bug-fix",
    val maxWorkflowsPerSweep: Int = 2,
    val maxWorkflowsPerDay: Int = 5,
    /** More critical incidents than this in one sweep = storm: alert only, no ticket, no workflow. */
    val stormThreshold: Int = 10,
)
