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
 * [MINUTE] and [HOUR] are interval units: the prompt fires every [RecurrenceDto.every]
 * minutes or hours, on a grid anchored at `startDate@timeUtc`. [WEEK] and [MONTH] are
 * calendar units: the prompt fires once per matching day at `timeUtc`.
 */
enum class SchedulerUnit {
    MINUTE,
    HOUR,
    WEEK,
    MONTH,
    ;

    /** True for the interval units ([MINUTE], [HOUR]), which use [RecurrenceDto.every]. */
    val isInterval: Boolean
        get() = this == MINUTE || this == HOUR
}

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
 * [unit] is MINUTE, HOUR, WEEK or MONTH.
 * [every] is the interval length for MINUTE and HOUR (required, >= 1): the prompt fires every
 * [every] minutes or hours, on a grid anchored at `startDate@timeUtc`. It must be absent (or 1)
 * for WEEK and MONTH.
 * [days] is an optional filter on days of the week (Java [DayOfWeek]); meaningful for WEEK,
 * MINUTE and HOUR (an interval slot fires only on those days) — ignored for MONTH. An empty
 * list means no day filter (WEEK fires on the same day-of-week as startDate every week).
 * [timeUtc] is the execution time in UTC, serialised as "HH:mm" by Jackson. For the interval
 * units it is the anchor of the grid (e.g. HOUR every 1 at 00:15 fires at hh:15).
 */
@Schema(name = "Recurrence")
data class RecurrenceDto(
    @field:NotNull(message = "unit must not be null")
    val unit: SchedulerUnit,
    val days: List<DayOfWeek> = emptyList(),
    @field:NotNull(message = "timeUtc must not be null")
    @field:JsonFormat(pattern = "HH:mm")
    val timeUtc: LocalTime,
    @field:Positive(message = "every must be > 0")
    @field:Schema(types = ["integer", "null"], description = "Interval length for MINUTE and HOUR units")
    val every: Int? = null,
) {
    @get:AssertTrue(message = "every is required (>= 1) for MINUTE and HOUR, and must be absent or 1 for WEEK and MONTH")
    @get:JsonIgnore
    val isEveryValidForUnit: Boolean
        get() = if (unit.isInterval) every != null && every >= 1 else every == null || every == 1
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

// ---------------------------------------------------------------------------
// Root DTO
// ---------------------------------------------------------------------------

/**
 * HTTP DTO for [io.whozoss.agentos.scheduledPrompt.ScheduledPrompt] entities.
 *
 * Scope is inferred from `(namespaceId, userId)` on POST:
 * - (null, null)  → platform (Super Admin only)
 * - (ns, null)    → namespace-scoped (WRITE on namespace)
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
)
