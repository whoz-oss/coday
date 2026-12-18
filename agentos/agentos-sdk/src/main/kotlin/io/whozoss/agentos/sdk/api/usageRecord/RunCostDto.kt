package io.whozoss.agentos.sdk.api.usageRecord

import java.time.Instant
import java.util.UUID

/** Known cost lower bound since the latest user message, including delegated/live work. */
data class RunCostDto(
    val caseId: UUID,
    val since: Instant,
    val cost: Double,
    val unknownCostCount: Long,
    val runCostThreshold: Double?,
    /** This case's next request is waiting on its own threshold or an ancestor's threshold. */
    val paused: Boolean,
    val active: Boolean,
    val liveTokens: Long,
    /** Readable pending limits for this case, its delegated work and its blocking ancestors. */
    val pausedCases: List<PausedCostDto> = emptyList(),
    /** Known cost attributed per category, same scope as [cost]. */
    val costBreakdown: CostBreakdownDto = CostBreakdownDto.ZERO,
)

/**
 * Known run cost attributed per category, same scope as [RunCostDto.cost]. input + output + cache <= cost; the
 * rest is known cost that cannot be attributed (older records, provider cost for a model without pricing).
 */
data class CostBreakdownDto(
    val input: Double,
    val output: Double,
    val cache: Double,
) {
    companion object {
        val ZERO = CostBreakdownDto(0.0, 0.0, 0.0)
    }
}

/** Cost of one cost window (since the latest user message, delegated work included) and the threshold guarding it. */
data class CostWindowDto(
    val cost: Double,
    val unknownCostCount: Long,
    /** Effective threshold of the window; null = no limit. */
    val threshold: Double?,
    val breakdown: CostBreakdownDto = CostBreakdownDto.ZERO,
)

data class PausedCostDto(
    val caseId: UUID,
    val cost: Double,
    val threshold: Double,
    /** The limit belongs to an ancestor of the requested case. */
    val ancestor: Boolean = false,
    /** The caller can confirm this specific case's limit; the write endpoint checks again. */
    val canContinue: Boolean = false,
)

data class ContinueCostRequest(
    val expectedThreshold: Double,
)

data class AdjustCostThresholdRequest(
    /** Threshold the client saw (optimistic check, same rule as [ContinueCostRequest]). */
    val expectedThreshold: Double,
    val threshold: Double,
)

interface RunCostApi {
    fun getRunCost(caseId: UUID): RunCostDto

    fun continueCostRun(
        caseId: UUID,
        request: ContinueCostRequest,
    ): RunCostDto

    fun adjustCostThreshold(
        caseId: UUID,
        request: AdjustCostThresholdRequest,
    ): RunCostDto

    fun stopCostRun(caseId: UUID)
}
