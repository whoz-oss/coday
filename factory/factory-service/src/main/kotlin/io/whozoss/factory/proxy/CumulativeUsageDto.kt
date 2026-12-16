package io.whozoss.factory.proxy

/** Boundary view of AgentOS lifetime case-tree union analytics. */
data class CumulativeUsageDto(
    val cost: Double,
    val unknownCostCount: Long,
    val totalTokens: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val cacheReadTokens: Long,
    val cacheWriteTokens: Long,
    val liveTokens: Long? = null,
    val byCaseId: Map<String, CumulativeUsageDto>? = null,
)

/** Outcome of one AgentOS case-tree usage read, for callers that must know WHY a read failed. */
sealed interface CumulativeUsageRead {
    data class Available(val usage: CumulativeUsageDto) : CumulativeUsageRead

    /** AgentOS answered 403 or 404: a status one requested case (or its ancestry) can cause for the whole batch. */
    data class Rejected(val status: Int) : CumulativeUsageRead

    /** Any other failure: other HTTP status, transport, empty body, invalid case id. [reason] is a short stable code. */
    data class Failed(val reason: String) : CumulativeUsageRead
}
