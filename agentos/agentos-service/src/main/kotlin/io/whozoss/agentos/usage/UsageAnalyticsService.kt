package io.whozoss.agentos.usage

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID

/**
 * Assembles the usage dashboards (platform, namespace, user) from the usage cube.
 *
 * The service holds no authorization: the controller decides which [UsageAnalyticsFilter] and which
 * [visibleNamespaceIds] a caller may use. It reads the cube once for the requested window and once for the
 * previous window of the same length (totals only, for the trend), then folds the cells into totals, a daily
 * timeline and leaderboards with the pure functions at the bottom of this file.
 *
 * Costs keep the lower-bound semantics of [UsageAggregate]: known costs are summed and unknown ones counted.
 */
@Service
class UsageAnalyticsService(
    private val usageRecordService: UsageRecordService,
    private val userService: UserService,
    private val namespaceService: NamespaceService,
) {
    /**
     * Build the report for [filter].
     *
     * [include] selects the optional leaderboards (agents and models are always present).
     * [visibleNamespaceIds] restricts the namespace names that may be revealed: a namespace outside the set is
     * labelled [OTHER_NAMESPACE_LABEL]; `null` means every name may be shown.
     *
     * @throws BadRequestException when `from` is after `to`, or the window is longer than [MAX_RANGE_DAYS] days.
     */
    fun report(
        filter: UsageAnalyticsFilter,
        rankBy: UsageRankBy,
        include: Set<UsageAnalyticsDimension>,
        visibleNamespaceIds: Set<UUID>? = null,
    ): UsageAnalyticsReport {
        validate(filter)
        val facts = usageRecordService.findFacts(filter)
        val previousTotals = sumUsage(usageRecordService.findFacts(previousPeriod(filter)).map { it.aggregate })

        val users = if (UsageAnalyticsDimension.USERS in include) userLeaderboard(facts, rankBy) else null
        val namespaces =
            if (UsageAnalyticsDimension.NAMESPACES in include) namespaceLeaderboard(facts, rankBy, visibleNamespaceIds) else null
        return UsageAnalyticsReport(
            from = filter.from,
            to = filter.to,
            totals = sumUsage(facts.map { it.aggregate }),
            previousTotals = previousTotals,
            activeUsers = facts.mapNotNull { it.userId }.distinct().size.toLong(),
            timeline = usageTimeline(facts, filter.from, filter.to),
            users = users,
            agents = leaderboard(facts, rankBy, { it.agentName }) { key -> key },
            models = leaderboard(facts, rankBy, { it.modelName }) { key -> key },
            namespaces = namespaces,
        )
    }

    private fun validate(filter: UsageAnalyticsFilter) {
        if (filter.from.isAfter(filter.to)) throw BadRequestException("'from' must not be after 'to'")
        if (Duration.between(filter.from, filter.to) > Duration.ofDays(MAX_RANGE_DAYS)) {
            throw BadRequestException("The period must not exceed $MAX_RANGE_DAYS days")
        }
    }

    private fun userLeaderboard(
        facts: List<UsageFact>,
        rankBy: UsageRankBy,
    ): UsageLeaderboard {
        val ranked = rank(facts, rankBy) { it.userId?.toString() ?: NO_USER_KEY }
        val ids = ranked.entries.mapNotNull { runCatching { UUID.fromString(it.key) }.getOrNull() }
        val names = if (ids.isEmpty()) emptyMap() else userService.findByIds(ids).associate { it.id to it.displayName() }
        return ranked.toLeaderboard { key ->
            when (key) {
                NO_USER_KEY -> NO_USER_LABEL
                else -> names[UUID.fromString(key)] ?: UNKNOWN_USER_LABEL
            }
        }
    }

    private fun namespaceLeaderboard(
        facts: List<UsageFact>,
        rankBy: UsageRankBy,
        visibleNamespaceIds: Set<UUID>?,
    ): UsageLeaderboard {
        val ranked = rank(facts, rankBy) { it.namespaceId.toString() }
        val revealable =
            ranked.entries
                .map { UUID.fromString(it.key) }
                .filter { visibleNamespaceIds == null || it in visibleNamespaceIds }
        val names = if (revealable.isEmpty()) emptyMap() else namespaceService.findByIds(revealable).associate { it.id to it.name }
        return ranked.toLeaderboard { key ->
            val id = UUID.fromString(key)
            when {
                visibleNamespaceIds != null && id !in visibleNamespaceIds -> OTHER_NAMESPACE_LABEL
                else -> names[id] ?: UNKNOWN_NAMESPACE_LABEL
            }
        }
    }

    private fun leaderboard(
        facts: List<UsageFact>,
        rankBy: UsageRankBy,
        keySelector: (UsageFact) -> String,
        label: (String) -> String,
    ): UsageLeaderboard = rank(facts, rankBy, keySelector).toLeaderboard(label)

    companion object : KLogging() {
        const val MAX_RANGE_DAYS = 366L
        const val LEADERBOARD_SIZE = 10
        const val NO_USER_KEY = "none"
        const val NO_USER_LABEL = "No user"
        const val UNKNOWN_USER_LABEL = "Unknown user"
        const val OTHER_NAMESPACE_LABEL = "Other namespace"
        const val UNKNOWN_NAMESPACE_LABEL = "Unknown namespace"
    }
}

/** A ranking before labels are resolved: the top keys and the number of keys left out. */
internal data class RankedKeys(
    val entries: List<RankedKey>,
    val otherCount: Int,
) {
    fun toLeaderboard(label: (String) -> String): UsageLeaderboard =
        UsageLeaderboard(
            entries = entries.map { UsageLeaderboardEntry(key = it.key, label = label(it.key), aggregate = it.aggregate) },
            otherCount = otherCount,
        )
}

internal data class RankedKey(
    val key: String,
    val aggregate: UsageAggregate,
)

/** The window of the same length that ends one millisecond before [filter] starts; same dimension filters. */
internal fun previousPeriod(filter: UsageAnalyticsFilter): UsageAnalyticsFilter {
    val length = Duration.between(filter.from, filter.to)
    val previousTo = filter.from.minusMillis(1)
    return filter.copy(from = previousTo.minus(length), to = previousTo)
}

/** Add up every field of [aggregates]: known costs are summed, unknown-cost counts are summed, never zeroed. */
internal fun sumUsage(aggregates: List<UsageAggregate>): UsageAggregate =
    aggregates.fold(UsageAggregate.EMPTY) { acc, next ->
        UsageAggregate(
            recordCount = acc.recordCount + next.recordCount,
            inputTokens = acc.inputTokens + next.inputTokens,
            outputTokens = acc.outputTokens + next.outputTokens,
            cacheReadTokens = acc.cacheReadTokens + next.cacheReadTokens,
            cacheWriteTokens = acc.cacheWriteTokens + next.cacheWriteTokens,
            totalTokens = acc.totalTokens + next.totalTokens,
            cost = acc.cost + next.cost,
            unknownCostCount = acc.unknownCostCount + next.unknownCostCount,
        )
    }

/** One point per UTC day from [from] to [to] inclusive, empty days included with [UsageAggregate.EMPTY]. */
internal fun usageTimeline(
    facts: List<UsageFact>,
    from: Instant,
    to: Instant,
): List<UsageTimelinePoint> {
    val byDay = facts.groupBy({ it.day }, { it.aggregate })
    val first = LocalDate.ofInstant(from, ZoneOffset.UTC)
    val last = LocalDate.ofInstant(to, ZoneOffset.UTC)
    return generateSequence(first) { it.plusDays(1) }
        .takeWhile { !it.isAfter(last) }
        .map { day -> UsageTimelinePoint(day, sumUsage(byDay[day].orEmpty())) }
        .toList()
}

/**
 * Group [facts] by [keySelector], order by tokens or known cost descending (ties by key ascending) and keep the
 * first [UsageAnalyticsService.LEADERBOARD_SIZE]; [RankedKeys.otherCount] is the number of keys left out.
 */
internal fun rank(
    facts: List<UsageFact>,
    rankBy: UsageRankBy,
    keySelector: (UsageFact) -> String,
): RankedKeys {
    val ranked =
        facts
            .groupBy(keySelector) { it.aggregate }
            .map { (key, aggregates) -> RankedKey(key, sumUsage(aggregates)) }
            .sortedWith(
                when (rankBy) {
                    UsageRankBy.TOKENS -> compareByDescending<RankedKey> { it.aggregate.totalTokens }
                    UsageRankBy.COST -> compareByDescending<RankedKey> { it.aggregate.cost }
                }.thenBy { it.key },
            )
    return RankedKeys(
        entries = ranked.take(UsageAnalyticsService.LEADERBOARD_SIZE),
        otherCount = (ranked.size - UsageAnalyticsService.LEADERBOARD_SIZE).coerceAtLeast(0),
    )
}
