package io.whozoss.agentos.usage

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Which usage records an analytics report reads. `null` means no restriction on that dimension.
 * [from] and [to] are both inclusive bounds on [UsageRecord.timestamp].
 */
data class UsageAnalyticsFilter(
    val from: Instant,
    val to: Instant,
    val namespaceId: UUID? = null,
    val userId: UUID? = null,
    val agentName: String? = null,
    val modelName: String? = null,
)

/**
 * One aggregated cell of the usage cube: one UTC day x namespace x user x agent x model.
 *
 * [modelName] is [UsageRecord.apiModelName], or `"unknown"` when there is none (same rule as
 * [UsageRecordRepository.aggregateByModel]). [userId] is null for records written without a user.
 */
data class UsageFact(
    val day: LocalDate,
    val namespaceId: UUID,
    val userId: UUID?,
    val agentName: String,
    val modelName: String,
    val aggregate: UsageAggregate,
)

/** How the leaderboards are ranked. */
enum class UsageRankBy { TOKENS, COST }

/** Optional leaderboards a report can carry; agents and models are always included. */
enum class UsageAnalyticsDimension { USERS, NAMESPACES }

/** Usage of one UTC day. */
data class UsageTimelinePoint(
    val day: LocalDate,
    val aggregate: UsageAggregate,
)

/** One ranked row: [key] is the stable identifier, [label] the readable name. */
data class UsageLeaderboardEntry(
    val key: String,
    val label: String,
    val aggregate: UsageAggregate,
)

/** The top rows of a ranking, and how many more keys exist beyond them. */
data class UsageLeaderboard(
    val entries: List<UsageLeaderboardEntry>,
    val otherCount: Int,
)

/** Everything the usage dashboards show for one filter. */
data class UsageAnalyticsReport(
    val from: Instant,
    val to: Instant,
    val totals: UsageAggregate,
    val previousTotals: UsageAggregate,
    val activeUsers: Long,
    val timeline: List<UsageTimelinePoint>,
    val users: UsageLeaderboard?,
    val agents: UsageLeaderboard,
    val models: UsageLeaderboard,
    val namespaces: UsageLeaderboard?,
)
