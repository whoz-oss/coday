package io.whozoss.agentos.chat

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.usage.LlmUsage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Unit tests for [UsageAccumulator].
 *
 * ## Null cost semantics
 *
 * `estimatedCostUsd = null` means "pricing not configured for this model".
 * The accumulator uses a sentinel UNSET state to distinguish "no entry yet" from
 * "at least one unpriced entry recorded":
 *
 * - Before any [UsageAccumulator.record] call: total cost is null (UNSET → null).
 * - First entry with non-null cost seeds the running total.
 * - Any subsequent entry with null cost contaminates the total permanently.
 * - First entry with null cost keeps the total null from the start.
 *
 * This means a mixed run (some priced models, some unpriced) produces null cost,
 * which is honest: the aggregate would otherwise be a silent undercount.
 */
class UsageAccumulatorUnitSpec :
    StringSpec({

        "initial total is LlmUsage.ZERO" {
            UsageAccumulator().total shouldBe LlmUsage.ZERO
        }

        "record accumulates a single entry" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, outputTokens = 50, totalTokens = 150))

            acc.total.inputTokens shouldBe 100L
            acc.total.outputTokens shouldBe 50L
            acc.total.totalTokens shouldBe 150L
        }

        "record accumulates multiple sequential entries" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, outputTokens = 50, totalTokens = 150, estimatedCostUsd = 0.001))
            acc.record(LlmUsage(inputTokens = 200, outputTokens = 80, totalTokens = 280, estimatedCostUsd = 0.002))

            acc.total.inputTokens shouldBe 300L
            acc.total.outputTokens shouldBe 130L
            acc.total.totalTokens shouldBe 430L
            acc.total.estimatedCostUsd shouldBe 0.003
        }

        "recording LlmUsage.ZERO does not change the total" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, totalTokens = 100))
            acc.record(LlmUsage.ZERO)

            acc.total.inputTokens shouldBe 100L
        }

        "record(LlmUsage.ZERO) on a fresh accumulator leaves hasData false" {
            // Regression: record(ZERO) used to transition costRef from UNSET to null,
            // making hasData return true even though no LLM call was ever made.
            // The guard at the top of record() now short-circuits on all-zero entries.
            val acc = UsageAccumulator()
            acc.record(LlmUsage.ZERO)

            acc.hasData shouldBe false
        }

        "record(LlmUsage.ZERO) multiple times leaves hasData false" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage.ZERO)
            acc.record(LlmUsage.ZERO)
            acc.record(LlmUsage.ZERO)

            acc.hasData shouldBe false
            acc.total shouldBe LlmUsage.ZERO
        }

        "non-zero tokens with null cost (unpriced model) sets hasData true and contaminates cost" {
            // LlmUsage with tokens but null cost must NOT be treated as ZERO.
            // This covers providers like Gemini/Ollama where pricing is not configured.
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 50, totalTokens = 50, estimatedCostUsd = null))

            acc.hasData shouldBe true
            acc.total.totalTokens shouldBe 50L
            acc.total.estimatedCostUsd shouldBe null
        }

        "null cost on the first entry: total cost is null" {
            // An unpriced model as the very first entry keeps cost null.
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, estimatedCostUsd = null))

            acc.total.estimatedCostUsd shouldBe null
        }

        "null cost after a priced entry contaminates the total" {
            // A priced model followed by an unpriced model: the aggregate is an undercount
            // and must be reported as null, not as the partial priced sum.
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, estimatedCostUsd = 0.001))
            acc.record(LlmUsage(inputTokens = 200, estimatedCostUsd = null))

            acc.total.estimatedCostUsd shouldBe null
        }

        "priced entry after an unpriced entry keeps cost null" {
            // Once contaminated, the total cost stays null regardless of subsequent entries.
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, estimatedCostUsd = null))
            acc.record(LlmUsage(inputTokens = 200, estimatedCostUsd = 0.002))

            acc.total.estimatedCostUsd shouldBe null
        }

        "context figures are null on a fresh accumulator" {
            val acc = UsageAccumulator()

            acc.lastContextTokens shouldBe null
            acc.lastContextWindow shouldBe null
        }

        "context figures reflect the last call, not the sum, with its window" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, outputTokens = 50, totalTokens = 150), contextWindow = 100_000)
            acc.record(
                LlmUsage(inputTokens = 200, cacheReadTokens = 3_000, cacheWriteTokens = 400, outputTokens = 80, totalTokens = 3_680),
                contextWindow = 200_000,
            )

            acc.lastContextTokens shouldBe 3_680L
            acc.lastContextWindow shouldBe 200_000L
        }

        "an all-zero record does not overwrite the context figures" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, outputTokens = 50, totalTokens = 150), contextWindow = 200_000)
            acc.record(LlmUsage.ZERO, contextWindow = 1_000)

            acc.lastContextTokens shouldBe 150L
            acc.lastContextWindow shouldBe 200_000L
        }

        "context tokens fall back to the total when only the total is known" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(totalTokens = 70))

            acc.lastContextTokens shouldBe 70L
            acc.lastContextWindow shouldBe null
        }

        "snapshot context figures are null on a fresh accumulator" {
            val snapshot = UsageAccumulator().snapshot()

            snapshot.contextTokens shouldBe null
            snapshot.contextWindow shouldBe null
        }

        "snapshot context figures are those of the last record, as one coherent pair" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, outputTokens = 50, totalTokens = 150), contextWindow = 100_000)
            acc.record(
                LlmUsage(inputTokens = 200, cacheReadTokens = 3_000, cacheWriteTokens = 400, outputTokens = 80, totalTokens = 3_680),
                contextWindow = 200_000,
            )

            val snapshot = acc.snapshot()
            snapshot.contextTokens shouldBe 3_680L
            snapshot.contextWindow shouldBe 200_000L
            snapshot.contextTokens shouldBe acc.lastContextTokens
            snapshot.contextWindow shouldBe acc.lastContextWindow
        }

        "cost split only sums the given splits of priced calls" {
            val acc = UsageAccumulator()
            acc.record(LlmUsage(inputTokens = 100, totalTokens = 100, estimatedCostUsd = 1.0), split = CostSplit(0.5, 0.25, 0.125))
            // Priced without split: its cost is known but never attributed.
            acc.record(LlmUsage(inputTokens = 100, totalTokens = 100, estimatedCostUsd = 2.0))
            // Unpriced: nothing to attribute.
            acc.record(LlmUsage(inputTokens = 50, totalTokens = 50, estimatedCostUsd = null))
            acc.record(LlmUsage(inputTokens = 10, totalTokens = 10, estimatedCostUsd = 0.5), split = CostSplit(0.25, 0.125, 0.0625))

            // Binary-exact values keep the double sums exact.
            acc.pricedCostSplit() shouldBe CostSplit(0.75, 0.375, 0.1875)
            acc.snapshot().costSplit shouldBe acc.pricedCostSplit()
            acc.snapshot().knownCost shouldBe 3.5
        }

        "cost split is zero on a fresh accumulator and without any split" {
            val acc = UsageAccumulator()
            acc.pricedCostSplit() shouldBe CostSplit.ZERO

            acc.record(LlmUsage(inputTokens = 10, totalTokens = 10, estimatedCostUsd = 0.5))

            acc.snapshot().costSplit shouldBe CostSplit.ZERO
        }

        "concurrent records produce the correct sum (CAS thread-safety)" {
            val acc = UsageAccumulator()
            val threads = 100
            val tokensPerThread = 10L

            runBlocking {
                val jobs =
                    (1..threads).map {
                        launch(Dispatchers.Default) {
                            acc.record(LlmUsage(inputTokens = tokensPerThread, totalTokens = tokensPerThread))
                        }
                    }
                jobs.forEach { it.join() }
            }

            acc.total.inputTokens shouldBe threads * tokensPerThread
            acc.total.totalTokens shouldBe threads * tokensPerThread
        }
    })
