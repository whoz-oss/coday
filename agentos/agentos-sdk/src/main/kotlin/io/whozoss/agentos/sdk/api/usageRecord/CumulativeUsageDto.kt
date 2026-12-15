package io.whozoss.agentos.sdk.api.usageRecord

import com.fasterxml.jackson.annotation.JsonInclude
import java.util.UUID

/** Lifetime union of the requested case trees, including in-flight agent usage. USD known lower bound. */
data class CumulativeUsageDto(
    val cost: Double,
    val unknownCostCount: Long,
    val totalTokens: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    /** Subset of totalTokens still in active accumulators. */
    val liveTokens: Long = 0,
    /** Usage attributed to the nearest requested ancestor. Entries are leaves and sum to the total. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val byCaseId: Map<UUID, CumulativeUsageDto>? = null,
)
