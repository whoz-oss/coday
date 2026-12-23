package io.whozoss.agentos.chat

import io.whozoss.agentos.sdk.usage.LlmUsage
import java.util.concurrent.CompletableFuture

/** One coherent snapshot per agent invocation, shared by all of its LLM calls. */
class UsageAccumulator {
    private var accumulated = LlmUsage.ZERO
    private var calls = 0L
    private var knownCost = 0.0
    private var unknownCalls = 0L
    private var priced = LlmUsage.ZERO
    private var unpriced = LlmUsage.ZERO
    private var pricedSplit = CostSplit.ZERO

    private var contextTokens: Long? = null
    private var contextWindow: Long? = null

    @Volatile var failed = false

    /** Gate evaluated before each request. Completing it resumes the same request/context. */
    var beforeCall: () -> CompletableFuture<Void> = { CompletableFuture.completedFuture(null) }

    @Synchronized
    fun record(
        usage: LlmUsage,
        contextWindow: Long? = null,
        split: CostSplit? = null,
    ) {
        if (usage.totalTokens == 0L && usage.inputTokens == 0L && usage.outputTokens == 0L &&
            usage.cacheReadTokens == 0L && usage.cacheWriteTokens == 0L &&
            (usage.estimatedCostUsd == null || usage.estimatedCostUsd == 0.0)
        ) {
            return
        }
        contextTokens =
            (usage.inputTokens + usage.cacheReadTokens + usage.cacheWriteTokens + usage.outputTokens)
                .takeIf { it > 0 } ?: usage.totalTokens
        this.contextWindow = contextWindow
        accumulated += usage
        calls++
        usage.estimatedCostUsd?.let {
            knownCost += it
            priced += usage
            pricedSplit += split ?: CostSplit.ZERO
        } ?: run {
            unknownCalls++
            unpriced += usage
        }
    }

    @get:Synchronized
    val total: LlmUsage get() = accumulated

    /** Context size of the last recorded LLM call (prompt incl. cache + its output); null before any call. */
    @get:Synchronized
    val lastContextTokens: Long? get() = contextTokens

    /** Context window of the model that served the last recorded LLM call; null when unknown. */
    @get:Synchronized
    val lastContextWindow: Long? get() = contextWindow

    @get:Synchronized
    val hasData: Boolean get() = calls > 0

    /** Separate priced/unpriced facts preserve known costs after a mixed run finishes. */
    @Synchronized
    fun recordGroups(): List<LlmUsage> = listOf(priced, unpriced).filter { it != LlmUsage.ZERO }

    /**
     * Part of the known cost attributed per category. The remainder of the known cost (calls recorded without
     * a split) is unattributed: it is never invented.
     */
    @Synchronized
    fun pricedCostSplit(): CostSplit = pricedSplit

    @Synchronized
    fun snapshot() = Snapshot(accumulated, calls, knownCost, unknownCalls, pricedSplit, contextTokens, contextWindow)

    data class Snapshot(
        val usage: LlmUsage,
        val calls: Long,
        val knownCost: Double,
        val unknownCalls: Long,
        val costSplit: CostSplit = CostSplit.ZERO,
        /** Context figures of the last recorded call, read in the same synchronized step as the totals. */
        val contextTokens: Long? = null,
        val contextWindow: Long? = null,
    )
}
