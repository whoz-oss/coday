package io.whozoss.agentos.sdk.api.scheduledPrompt

import com.fasterxml.jackson.annotation.JsonFormat
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Positive
import tools.jackson.databind.JsonNode
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

// ---------------------------------------------------------------------------
// Enums
// ---------------------------------------------------------------------------

/**
 * Recurrence unit.
 *
 * MINUTE, HOUR and DAY are fixed periods anchored on `startDate@timeUtc` (every N units).
 * WEEK and MONTH follow the calendar.
 */
enum class SchedulerUnit { MINUTE, HOUR, DAY, WEEK, MONTH }

/** Controls when a scheduled prompt stops executing. */
enum class SchedulerEndType {
    /** Runs indefinitely. */
    NEVER,

    /** Stops before [PlanningDto.endDate] (exclusive). The run scheduled on endDate itself does NOT fire. Must be strictly after [PlanningDto.startDate]. */
    ON_DATE,

    /** Stops after [PlanningDto.maxOccurrenceCount] executions. */
    OCCURRENCES,
}

// ---------------------------------------------------------------------------
// Nested DTOs
// ---------------------------------------------------------------------------

/**
 * Recurrence schedule: how often and at what time the scheduled prompt fires.
 *
 * [unit] is MINUTE, HOUR, DAY, WEEK or MONTH.
 * [days] is an optional filter on days of the week (Java [DayOfWeek]); only applies
 * to WEEK — ignored for the other units. An empty list means no day filter (fires on the same
 * day-of-week as startDate every week).
 * [interval] is the number of units between two runs (see its own KDoc for the bounds).
 * [timeUtc] is the execution time in UTC, serialised as "HH:mm" by Jackson. For MINUTE, HOUR and
 * DAY it is the time of the first run on startDate.
 */
@Schema(name = "Recurrence")
data class RecurrenceDto(
    @field:NotNull(message = "unit must not be null")
    val unit: SchedulerUnit,
    val days: List<DayOfWeek> = emptyList(),
    /** Every N units. MINUTE 1–59, HOUR 1–23, DAY 1–31. Always 1 for WEEK and MONTH. */
    val interval: Int = 1,
    @field:NotNull(message = "timeUtc must not be null")
    @field:JsonFormat(pattern = "HH:mm")
    val timeUtc: LocalTime,
) {
    @get:AssertTrue(message = "interval must be 1-59 for MINUTE, 1-23 for HOUR, 1-31 for DAY and 1 for WEEK or MONTH")
    @get:JsonIgnore
    val isIntervalValid: Boolean
        get() =
            when (unit) {
                SchedulerUnit.MINUTE -> interval in 1..59
                SchedulerUnit.HOUR -> interval in 1..23
                SchedulerUnit.DAY -> interval in 1..31
                SchedulerUnit.WEEK, SchedulerUnit.MONTH -> interval == 1
            }
}

/**
 * Planning window: when the schedule starts and when (if ever) it ends.
 *
 * [startDate] is the earliest date on which a firing may occur.
 * [endType] controls termination:
 * - NEVER: runs indefinitely.
 * - ON_DATE: stops before [endDate] at 00:00 UTC (exclusive, required, must be strictly after [startDate]).
 * - OCCURRENCES: stops after [maxOccurrenceCount] executions (required, > 0).
 */
@Schema(name = "Planning")
data class PlanningDto(
    @field:NotNull(message = "startDate must not be null")
    val startDate: LocalDate,
    @field:NotNull(message = "endType must not be null")
    val endType: SchedulerEndType,
    val endDate: LocalDate? = null,
    @field:Positive(message = "maxOccurrenceCount must be > 0")
    val maxOccurrenceCount: Int? = null,
) {
    @get:AssertTrue(message = "endDate is required and must be after startDate when endType is ON_DATE")
    @get:JsonIgnore
    val isEndDateValidForOnDate: Boolean
        get() = endType != SchedulerEndType.ON_DATE || (endDate != null && endDate.isAfter(startDate))

    @get:AssertTrue(message = "maxOccurrenceCount is required when endType is OCCURRENCES")
    @get:JsonIgnore
    val isMaxOccurrenceCountValidForOccurrences: Boolean
        get() = endType != SchedulerEndType.OCCURRENCES || maxOccurrenceCount != null
}

/**
 * A run of a scheduled prompt, as returned by the "run now" endpoint.
 *
 * [status] is CLAIMED, SKIPPED, RUNNING, DONE or FAILED. [trigger] is SCHEDULE or MANUAL.
 * Both are strings because the enums live in the service module.
 */
@Schema(name = "ScheduledPromptRun")
data class ScheduledPromptRunDto(
    val id: UUID,
    val scheduledPromptId: UUID,
    val scheduledFor: Instant,
    /** CLAIMED, SKIPPED, RUNNING, DONE or FAILED. */
    val status: String,
    /** SCHEDULE or MANUAL. */
    val trigger: String,
)

// ---------------------------------------------------------------------------
// Root DTO
// ---------------------------------------------------------------------------

/**
 * HTTP DTO for [io.whozoss.agentos.scheduledPrompt.ScheduledPrompt] entities.
 *
 * Scope is inferred from `(namespaceId, userId)` on POST:
 * - (null, null)  → platform (Super Admin only)
 * - (ns, null)    → namespace-scoped (MAINTAIN on namespace: Maintainer or Admin)
 * - (null, me)    → user-global (authenticated only)
 * - (ns, me)      → user × namespace (READ on namespace)
 *
 * On PUT, [namespaceId], [userId] and [agentConfigId] are immutable.
 *
 * [promptContent] is the opening message sent to the agent; the backend manages
 * the linked Prompt entity automatically.
 *
 * [recurrence] describes how often and at what time the scheduled prompt fires.
 * [planning] describes the start date and end condition. Cross-field constraints
 * (endDate after startDate, maxOccurrenceCount required) are validated directly on
 * [PlanningDto] via Bean Validation, cascaded here by `@Valid`.
 */
@Schema(name = "ScheduledPrompt")
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ScheduledPromptDto(
    val id: UUID? = null,
    @field:Schema(types = ["string", "null"], format = "uuid")
    val namespaceId: UUID? = null,
    @field:Schema(types = ["string", "null"], format = "uuid")
    val userId: UUID? = null,
    @field:NotNull(message = "agentConfigId must not be null")
    val agentConfigId: UUID,
    @field:NotBlank(message = "promptContent must not be blank")
    val promptContent: String,
    @field:NotBlank(message = "name must not be blank")
    val name: String,
    val description: String? = null,
    @field:NotNull(message = "recurrence must not be null")
    @field:Valid
    val recurrence: RecurrenceDto,
    @field:NotNull(message = "planning must not be null")
    @field:Valid
    val planning: PlanningDto,
    val enabled: Boolean = true,
    /**
     * Whether each run's case gets a Git worktree. False (default) creates an ordinary case whatever the
     * namespace's automation is. True requires one: the run fails when none can be created.
     */
    val worktree: Boolean = false,
    /**
     * Namespace members this scheduled prompt runs for. Empty (default) = every member the agent is deployed to.
     * Non-empty = only those of them: a listed user who is not (or no longer) a deployment target gets nothing.
     * Namespace scope only (422 on a platform prompt). Replaced as a whole on PUT.
     */
    val targetUserIds: List<UUID> = emptyList(),
    /** Next scheduled run time (UTC). Read-only: calculated by the backend, ignored on POST/PUT. */
    val nextRunAt: Instant? = null,
    /** Last time this scheduled prompt was triggered. Read-only. Null until first run. */
    val lastRunAt: Instant? = null,
    val createdBy: String? = null,
    val createdOn: Instant? = null,
    val updatedBy: String? = null,
    val updatedOn: Instant? = null,
    /** True when soft-deleted, false when active. Read-only. */
    val removed: Boolean = false,
    /**
     * Opaque metadata map for external consumers.
     * AgentOS persists this field as-is without interpreting its content.
     * External consumers store their own metadata here (e.g. `isStandard`).
     */
    val externalMetadata: Map<String, Any?>? = null,
    /**
     * What a LOOP agent runs for this scheduled prompt, as an opaque JSON object, like
     * [io.whozoss.agentos.sdk.api.agentConfig.AgentConfigDto.loopConfig] (rejected with 422 for any other agent).
     * Replaced as a whole on PUT: null clears it. See `io.whozoss.agentos.agent.AgentLoop`.
     *
     * The explicit `ref` in the [Schema] below keeps this property's description beside the `$ref`, instead of letting
     * it be written into the shared `JsonNode` component, where it would show on every other JsonNode field of the API.
     */
    @field:Schema(
        description = "Loop payload run by a LOOP agent for this scheduled prompt, overriding the agent's loopConfig.",
        ref = "#/components/schemas/JsonNode",
    )
    val flowConfiguration: JsonNode? = null,
)
