package io.whozoss.agentos.scheduledPrompt

import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerEndType
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.entity.Entity
import io.whozoss.agentos.sdk.entity.EntityMetadata
import tools.jackson.databind.JsonNode
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

// ---------------------------------------------------------------------------
// Nested domain value objects
// ---------------------------------------------------------------------------

/**
 * Describes how often and at what time a [ScheduledPrompt] fires.
 *
 * [unit] is MINUTE, HOUR, DAY, WEEK or MONTH.
 * [days] is an optional filter on days of the week; only meaningful for WEEK
 * (ignored for the other units). Empty list = fires on the same day-of-week as startDate.
 * [interval] is used by the fixed-period units MINUTE, HOUR and DAY (every N units); always 1 for WEEK and MONTH.
 * [timeUtc] is the execution time in UTC (first run time on startDate for the fixed-period units).
 */
data class Recurrence(
    val unit: SchedulerUnit,
    val days: List<DayOfWeek> = emptyList(),
    val interval: Int = 1,
    val timeUtc: LocalTime,
)

/**
 * Describes the planning window of a [ScheduledPrompt].
 *
 * [startDate] is the earliest execution date.
 * [endType] controls termination:
 * - NEVER: runs indefinitely.
 * - ON_DATE: stops after [endDate] (required, strictly after [startDate]).
 * - OCCURRENCES: stops after [maxOccurrenceCount] executions (required, > 0).
 */
data class Planning(
    val startDate: LocalDate,
    val endType: SchedulerEndType = SchedulerEndType.NEVER,
    val endDate: LocalDate? = null,
    val maxOccurrenceCount: Int? = null,
)

// ---------------------------------------------------------------------------
// Aggregate root
// ---------------------------------------------------------------------------

/**
 * Declares a periodic prompt run: which agent to invoke, on what recurrence, within
 * what planning window.
 *
 * ### Scope model
 *
 * | namespaceId | userId | Scope          | Priority   |
 * |-------------|--------|----------------|------------|
 * | null        | null   | Platform       | 0 (lowest) |
 * | null        | set    | User-global    | 1          |
 * | set         | null   | Namespace      | 2          |
 * | set         | set    | User×Namespace | 3 (highest)|
 *
 * ### Agent targeting
 *
 * [agentConfigId] is always required. Access control is enforced via the DEPLOYED_TO graph.
 *
 * ### Prompt reference
 *
 * [promptId] references a generic Prompt (agentConfigId = null) created and managed
 * automatically by the backend. Not exposed in the public API.
 *
 * ### Schedule
 *
 * [recurrence] describes the interval and time-of-day.
 * [planning] describes the date window and end condition.
 *
 * ### Name
 *
 * [name] is a free-form label (e.g. "Daily Digest", "Weekly Report").
 * It is normalized to a slug for the `tripleKey` uniqueness constraint via [ScheduledPromptNode.computeTripleKey],
 * so "Daily Digest" and "daily digest" would conflict in the same scope.
 */
data class ScheduledPrompt(
    override val metadata: EntityMetadata = EntityMetadata(),
    val namespaceId: UUID? = null,
    val userId: UUID? = null,
    val agentConfigId: UUID,
    /**
     * Reference to a generic Prompt (agentConfigId = null).
     * Managed by the backend; not exposed in the public API.
     */
    val promptTemplateId: UUID,
    val name: String,
    val description: String? = null,
    val recurrence: Recurrence,
    val planning: Planning,
    val enabled: Boolean = true,
    /**
     * Whether each run's case gets a Git worktree. False (default) creates an ordinary case whatever the
     * namespace's automation is. True requires one: the run fails when none can be created.
     */
    val worktree: Boolean = false,
    /**
     * Users this scheduled prompt runs for. Empty (default) = every user the agent is deployed to in the namespace.
     * Non-empty = only those of them: the selection narrows the deployment targets, it never adds a user.
     * Namespace scope only.
     */
    val targetUserIds: List<UUID> = emptyList(),
    /** Next scheduled run time (UTC). Calculated on create/update, recalculated on re-enable. */
    val nextRunAt: Instant,
    /** Last time this scheduled prompt was triggered. Null until first run. */
    val lastRunAt: Instant? = null,
    /**
     * Opaque metadata map for external consumers.
     * AgentOS persists this field as-is without interpreting its content.
     */
    val externalMetadata: Map<String, Any?>? = null,
    /**
     * Loop payload a LOOP agent runs for this scheduled prompt, as an opaque JSON object (refused on any other
     * agent). See [io.whozoss.agentos.agent.AgentLoop].
     */
    val flowConfiguration: JsonNode? = null,
) : Entity
