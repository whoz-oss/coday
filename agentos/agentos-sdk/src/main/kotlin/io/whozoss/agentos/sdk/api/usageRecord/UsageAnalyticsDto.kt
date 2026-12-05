package io.whozoss.agentos.sdk.api.usageRecord

import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.time.LocalDate

/** Everything a usage dashboard shows for one filter (period, agent, model, user, namespace). */
@Schema(name = "UsageAnalytics")
data class UsageAnalyticsDto(
    val from: Instant,
    val to: Instant,
    val totals: UsageAggregateDto,
    /** Totals of the previous period of the same length, for the trend. */
    val previousTotals: UsageAggregateDto,
    /** Distinct users with usage in the period. */
    val activeUsers: Long,
    /** One point per UTC day of the period, empty days included. */
    val timeline: List<UsageTimelinePointDto>,
    /** Absent on the user-level view. */
    val users: UsageLeaderboardDto? = null,
    val agents: UsageLeaderboardDto,
    val models: UsageLeaderboardDto,
    /** Absent on the namespace-level view. */
    val namespaces: UsageLeaderboardDto? = null,
)

/** Usage of one UTC day. */
@Schema(name = "UsageTimelinePoint")
data class UsageTimelinePointDto(
    /** ISO date (`2026-09-01`), UTC. */
    val day: LocalDate,
    val aggregate: UsageAggregateDto,
)

/** The top rows of a ranking and the number of further keys that are not listed. */
@Schema(name = "UsageLeaderboard")
data class UsageLeaderboardDto(
    val entries: List<UsageLeaderboardEntryDto>,
    val otherCount: Int,
)

/** One ranked row: [key] is the stable identifier (filter value), [label] the readable name. */
@Schema(name = "UsageLeaderboardEntry")
data class UsageLeaderboardEntryDto(
    val key: String,
    val label: String,
    val aggregate: UsageAggregateDto,
)

/** How the leaderboards are ranked. */
@Schema(name = "UsageRankBy")
enum class UsageRankByDto { TOKENS, COST }
