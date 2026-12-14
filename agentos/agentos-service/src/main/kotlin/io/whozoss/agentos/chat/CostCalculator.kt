package io.whozoss.agentos.chat

import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.usage.LlmUsage
import mu.KLogging
import org.springframework.ai.chat.metadata.Usage
import org.springframework.ai.chat.model.ChatResponse
import java.util.concurrent.ConcurrentHashMap

/**
 * Normalises provider token counts into [LlmUsage] without introducing provider dependencies in the SDK.
 *
 * Since Spring AI 2.0 the portable [Usage] contract carries the prompt-cache counts
 * ([Usage.getCacheReadInputTokens], [Usage.getCacheWriteInputTokens]), so no provider-native type is read.
 * Since Spring AI 2.1 the prompt count includes the cached tokens for every provider (checked in the 2.1.0 sources),
 * so the cache counts are subtracted from it to avoid double-counting:
 * - Anthropic: `promptTokens` is the native `input_tokens` plus `cache_read_input_tokens` and
 *   `cache_creation_input_tokens` (on `message_delta` when streaming), which are the cache read and write counts.
 *   Spring AI 2.0 reported `input_tokens` alone.
 * - OpenAI / vLLM on chat completions: `promptTokens` is `prompt_tokens`, which includes
 *   `prompt_tokens_details.cached_tokens` (the cache read count). There is no cache write count.
 * - OpenAI on the Responses API: `promptTokens` is `input_tokens`, which includes both cache counts
 *   (`cached_tokens` and `cache_write_tokens` of `input_tokens_details`).
 *
 * A response without provider usage (no native usage object) is unknown cost, never a zero-input estimate. Spring AI
 * only drops the native usage when it sums several responses; AgentOS never asks it to, so a response that carries
 * token counts without one is logged once per provider: cost accounting is then off for that provider.
 * Prices are snapshotted from the model used by the call; historical costs never change.
 */
object CostCalculator : KLogging() {
    private val warned = ConcurrentHashMap.newKeySet<AiApiType>()

    private data class Input(
        val tokens: Long,
        val read: Long,
        val write: Long,
    )

    fun extract(
        response: ChatResponse,
        apiType: AiApiType,
        modelConfig: AiModel,
    ): LlmUsage {
        val usage = response.metadata.usage ?: return LlmUsage.ZERO
        val output = usage.completionTokens?.toLong() ?: 0L
        val total = usage.totalTokens?.toLong() ?: 0L
        val input = input(usage, apiType)
        // Anthropic cache-only responses have zero generic counts. Inspect cache usage
        // before discarding an empty chunk (also important on cancellation).
        if (total == 0L && (usage.promptTokens ?: 0) == 0 && output == 0L &&
            (input == null || input.tokens + input.read + input.write == 0L)
        ) {
            return LlmUsage.ZERO
        }
        return LlmUsage(
            inputTokens = input?.tokens ?: 0,
            outputTokens = output,
            cacheReadTokens = input?.read ?: 0,
            cacheWriteTokens = input?.write ?: 0,
            totalTokens = total,
            estimatedCostUsd = input?.let { estimate(modelConfig.pricing, it, output) },
        )
    }

    /**
     * Input / output / cache parts of the estimate of [usage]. Null when the cost was not estimable or the model
     * has no pricing. By construction `split.total` equals `usage.estimatedCostUsd` when it comes from [extract].
     */
    fun split(
        usage: LlmUsage,
        pricing: ModelPricing?,
    ): CostSplit? =
        when {
            pricing == null || pricing.isEmpty || usage.estimatedCostUsd == null -> {
                null
            }

            else -> {
                CostSplit(
                    input = usage.inputTokens * (pricing.inputMTokens ?: 0.0) / 1_000_000.0,
                    output = usage.outputTokens * (pricing.outputMTokens ?: 0.0) / 1_000_000.0,
                    cache =
                        (
                            usage.cacheReadTokens * (
                                pricing.cacheRead
                                    ?: 0.0
                            ) + usage.cacheWriteTokens * (pricing.cacheWrite ?: 0.0)
                        ) /
                            1_000_000.0,
                )
            }
        }

    private fun input(
        usage: Usage,
        apiType: AiApiType,
    ): Input? {
        if (usage.nativeUsage == null) {
            val counted = (usage.promptTokens ?: 0) > 0 || (usage.completionTokens ?: 0) > 0
            if (counted && warned.add(apiType)) {
                logger.warn { "Usage of $apiType carries token counts without provider usage: its cost stays unknown" }
            }
            return null
        }
        val prompt = usage.promptTokens.nonNegative()
        val read = usage.cacheReadInputTokens.nonNegative()
        val write = usage.cacheWriteInputTokens.nonNegative()
        return when (apiType) {
            AiApiType.Anthropic, AiApiType.OpenAI, AiApiType.vLLM -> Input((prompt - read - write).coerceAtLeast(0), read, write)
            else -> null // Counts cannot be reliably normalised for these providers yet.
        }
    }

    private fun Number?.nonNegative(): Long = this?.toLong()?.coerceAtLeast(0) ?: 0L

    private fun estimate(
        pricing: ModelPricing?,
        input: Input,
        output: Long,
    ): Double? {
        if (pricing == null || pricing.isEmpty) return null
        // ModelPricing's existing contract treats omitted individual rates as zero.
        val cost =
            (
                input.tokens * (pricing.inputMTokens ?: 0.0) + output * (pricing.outputMTokens ?: 0.0) +
                    input.read * (pricing.cacheRead ?: 0.0) + input.write * (pricing.cacheWrite ?: 0.0)
            ) / 1_000_000.0
        return cost.takeIf { it.isFinite() && it >= 0 }
    }

    /**
     * [usage] with [writes] of its input tokens counted as cache writes, for a provider that reports them outside the
     * standard usage (Requesty's `caching_tokens`): the prompt size is unchanged, and the estimate, when there is
     * one, is computed again with the cache write price.
     */
    fun withCacheWrites(
        usage: LlmUsage,
        writes: Long,
        pricing: ModelPricing?,
    ): LlmUsage {
        val moved = writes.coerceIn(0, usage.inputTokens)
        val input = Input(usage.inputTokens - moved, usage.cacheReadTokens, usage.cacheWriteTokens + moved)
        return usage.copy(
            inputTokens = input.tokens,
            cacheWriteTokens = input.write,
            estimatedCostUsd = usage.estimatedCostUsd?.let { estimate(pricing, input, usage.outputTokens) },
        )
    }
}
