package io.whozoss.agentos.usage

import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.sdk.api.usageRecord.UsageAggregateDto
import io.whozoss.agentos.sdk.api.usageRecord.UsageAnalyticsDto
import io.whozoss.agentos.sdk.api.usageRecord.UsageLeaderboardDto
import io.whozoss.agentos.sdk.api.usageRecord.UsageLeaderboardEntryDto
import io.whozoss.agentos.sdk.api.usageRecord.UsageRankByDto
import io.whozoss.agentos.sdk.api.usageRecord.UsageTimelinePointDto
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.format.annotation.DateTimeFormat
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID

/**
 * Read-only usage analytics for the three dashboards: platform, namespace and user.
 *
 * ## Authorization
 *
 * - [platformUsageAnalytics]: super-admin only.
 * - [namespaceUsageAnalytics]: Namespace `WRITE` (= ADMIN), the rule of the namespace aggregation endpoints of
 *   [UsageRecordController]. A namespace MEMBER never sees other users' usage.
 * - [myUsageAnalytics]: any authenticated user, always restricted to the caller's own records. The endpoint takes
 *   no user id: the filter is built from the current user, never from the request.
 *
 * Every endpoint answers 503 when `agentos.usage.enabled` is false, before any data is read.
 */
@RestController
@RequestMapping("/api/usage-analytics", produces = [MediaType.APPLICATION_JSON_VALUE])
class UsageAnalyticsController(
    private val analytics: UsageAnalyticsService,
    private val userService: UserService,
    private val namespaceService: NamespaceService,
    private val usageConfig: UsageConfigProperties = UsageConfigProperties(),
) {
    @GetMapping("/platform")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    fun platformUsageAnalytics(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: Instant,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: Instant,
        @RequestParam(required = false) agentName: String?,
        @RequestParam(required = false) modelName: String?,
        @RequestParam(required = false) namespaceId: UUID?,
        @RequestParam(required = false) userId: UUID?,
        @RequestParam(defaultValue = "TOKENS") rankBy: UsageRankByDto,
    ): UsageAnalyticsDto {
        requireEnabled()
        val filter = UsageAnalyticsFilter(from, to, namespaceId, userId, agentName, modelName)
        return analytics
            .report(
                filter = filter,
                rankBy = rankBy.toDomain(),
                include = setOf(UsageAnalyticsDimension.USERS, UsageAnalyticsDimension.NAMESPACES),
            ).toDto()
    }

    @GetMapping("/namespaces/{namespaceId}")
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun namespaceUsageAnalytics(
        @PathVariable namespaceId: UUID,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: Instant,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: Instant,
        @RequestParam(required = false) agentName: String?,
        @RequestParam(required = false) modelName: String?,
        @RequestParam(required = false) userId: UUID?,
        @RequestParam(defaultValue = "TOKENS") rankBy: UsageRankByDto,
    ): UsageAnalyticsDto {
        requireEnabled()
        val filter = UsageAnalyticsFilter(from, to, namespaceId, userId, agentName, modelName)
        return analytics
            .report(filter = filter, rankBy = rankBy.toDomain(), include = setOf(UsageAnalyticsDimension.USERS))
            .toDto()
    }

    @GetMapping("/me")
    @PreAuthorize("isAuthenticated()")
    fun myUsageAnalytics(
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) from: Instant,
        @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) to: Instant,
        @RequestParam(required = false) agentName: String?,
        @RequestParam(required = false) modelName: String?,
        @RequestParam(required = false) namespaceId: UUID?,
        @RequestParam(defaultValue = "TOKENS") rankBy: UsageRankByDto,
    ): UsageAnalyticsDto {
        requireEnabled()
        val me = userService.getCurrentUser()
        // findIdsVisibleTo has no super-admin bypass (only hasPermission does): a super-admin may see every name.
        val visibleNamespaceIds =
            when {
                me.isAdmin -> null
                else -> namespaceService.findIdsVisibleTo(me.id.toString(), Action.READ).toSet()
            }
        val filter = UsageAnalyticsFilter(from, to, namespaceId, me.id, agentName, modelName)
        return analytics
            .report(
                filter = filter,
                rankBy = rankBy.toDomain(),
                include = setOf(UsageAnalyticsDimension.NAMESPACES),
                visibleNamespaceIds = visibleNamespaceIds,
            ).toDto()
    }

    private fun requireEnabled() {
        if (!usageConfig.enabled) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Usage tracking is disabled")
        }
    }

    companion object : KLogging()
}

// ---------------------------------------------------------------------------
// Mapping: domain <-> DTO
// ---------------------------------------------------------------------------

private fun UsageRankByDto.toDomain() =
    when (this) {
        UsageRankByDto.TOKENS -> UsageRankBy.TOKENS
        UsageRankByDto.COST -> UsageRankBy.COST
    }

private fun UsageAnalyticsReport.toDto() =
    UsageAnalyticsDto(
        from = from,
        to = to,
        totals = totals.toDto(),
        previousTotals = previousTotals.toDto(),
        activeUsers = activeUsers,
        timeline = timeline.map { UsageTimelinePointDto(day = it.day, aggregate = it.aggregate.toDto()) },
        users = users?.toDto(),
        agents = agents.toDto(),
        models = models.toDto(),
        namespaces = namespaces?.toDto(),
    )

private fun UsageLeaderboard.toDto() =
    UsageLeaderboardDto(
        entries = entries.map { UsageLeaderboardEntryDto(key = it.key, label = it.label, aggregate = it.aggregate.toDto()) },
        otherCount = otherCount,
    )

private fun UsageAggregate.toDto() =
    UsageAggregateDto(
        recordCount = recordCount,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cacheReadTokens = cacheReadTokens,
        cacheWriteTokens = cacheWriteTokens,
        totalTokens = totalTokens,
        cost = cost,
        unknownCostCount = unknownCostCount,
    )
