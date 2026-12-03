package io.whozoss.agentos.chat

/**
 * Cost of LLM usage attributed per token category (USD). Display data only: the cost gate and the
 * thresholds read the total cost, never this split. Service-internal on purpose, the plugin SDK
 * ([io.whozoss.agentos.sdk.usage.LlmUsage]) does not carry it.
 */
data class CostSplit(
    val input: Double,
    val output: Double,
    val cache: Double,
) {
    val total: Double get() = input + output + cache

    operator fun plus(other: CostSplit) = CostSplit(input + other.input, output + other.output, cache + other.cache)

    /**
     * Same proportions, summing to [target] (the provider-reported cost replaces the estimate).
     * Null when [target] is unknown or this split is empty: nothing can be attributed.
     */
    fun scaledTo(target: Double?): CostSplit? =
        when {
            target == null || total <= 0.0 -> null
            else -> (target / total).let { CostSplit(input * it, output * it, cache * it) }
        }

    companion object {
        val ZERO = CostSplit(0.0, 0.0, 0.0)
    }
}
