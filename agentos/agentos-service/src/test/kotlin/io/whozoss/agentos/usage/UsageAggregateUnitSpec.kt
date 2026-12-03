package io.whozoss.agentos.usage

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for aggregation semantics via [InMemoryUsageRecordRepository].
 *
 * These tests validate:
 * - Unknown-cost tracking: known costs remain summed and unpriced records are counted
 * - Tree aggregation: root + descendants are all included
 * - Token counts always sum normally regardless of cost nullability
 *
 * Cost values use exact binary-representable doubles (powers of 0.5 / 0.25 / 0.125)
 * to avoid floating-point accumulation errors in assertions.
 */
class UsageAggregateUnitSpec : StringSpec({

    val nsId: UUID = UUID.randomUUID()
    val userId: UUID = UUID.randomUUID()

    fun record(
        caseId: UUID,
        agentName: String = "agent",
        apiModelName: String? = "gpt-4",
        totalTokens: Long = 100L,
        cost: Double? = 0.25,
        userId: UUID? = null,
        timestamp: Instant = Instant.now(),
        inputCost: Double? = null,
        outputCost: Double? = null,
        cacheCost: Double? = null,
    ) = UsageRecord(
        metadata = EntityMetadata(),
        namespaceId = nsId,
        caseId = caseId,
        userId = userId,
        source = UsageSource.LLM,
        outcome = UsageOutcome.COMPLETED,
        agentName = agentName,
        apiModelName = apiModelName,
        totalTokens = totalTokens,
        inputTokens = totalTokens / 2,
        outputTokens = totalTokens / 2,
        cost = cost,
        inputCost = inputCost,
        outputCost = outputCost,
        cacheCost = cacheCost,
        timestamp = timestamp,
    )

    // =========================================================================
    // aggregateByCaseId
    // =========================================================================

    "aggregateByCaseId returns EMPTY when no records exist" {
        val repo = InMemoryUsageRecordRepository()
        repo.aggregateByCaseId(UUID.randomUUID()) shouldBe UsageAggregate.EMPTY
    }

    "aggregateByCaseId sums tokens and cost across records" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        repo.save(record(caseId, totalTokens = 100L, cost = 0.25))
        repo.save(record(caseId, totalTokens = 200L, cost = 0.50))

        val agg = repo.aggregateByCaseId(caseId)
        agg.totalTokens shouldBe 300L
        agg.recordCount shouldBe 2L
        agg.cost shouldBe 0.75
    }

    "aggregateByCaseId preserves known cost and counts unknown costs" {
        // One unpriced record is counted without discarding the known-cost lower bound.
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        repo.save(record(caseId, totalTokens = 100L, cost = 0.25))
        repo.save(record(caseId, totalTokens = 200L, cost = null)) // unpriced

        val agg = repo.aggregateByCaseId(caseId)
        agg.totalTokens shouldBe 300L // tokens sum normally
        agg.cost shouldBe 0.25         // known-cost lower bound is preserved
        agg.unknownCostCount shouldBe 1L
    }

    // =========================================================================
    // aggregateByCaseTree
    // =========================================================================

    "aggregateByCaseTree includes root case records" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25))

        val agg = repo.aggregateByCaseTree(rootId)
        agg.totalTokens shouldBe 100L
        agg.recordCount shouldBe 1L
    }

    "aggregateByCaseTree includes direct child records" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val childId = UUID.randomUUID()
        repo.linkParentToChild(rootId, childId)
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25))
        repo.save(record(childId, totalTokens = 200L, cost = 0.50))

        val agg = repo.aggregateByCaseTree(rootId)
        agg.totalTokens shouldBe 300L
        agg.recordCount shouldBe 2L
        agg.cost shouldBe 0.75
    }

    "aggregateByCaseTree includes multi-level descendants" {
        // root -> child -> grandchild: two levels of delegation.
        // Use exact binary-representable costs: 0.25 + 0.50 + 0.25 = 1.0 exactly.
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val childId = UUID.randomUUID()
        val grandchildId = UUID.randomUUID()
        repo.linkParentToChild(rootId, childId)
        repo.linkParentToChild(childId, grandchildId)
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25))
        repo.save(record(childId, totalTokens = 200L, cost = 0.50))
        repo.save(record(grandchildId, totalTokens = 300L, cost = 0.25))

        val agg = repo.aggregateByCaseTree(rootId)
        agg.totalTokens shouldBe 600L
        agg.recordCount shouldBe 3L
        agg.cost shouldBe 1.0
    }

    "aggregateByCaseTree preserves known cost and counts unknown descendant costs" {
        // Root is priced, child is not: preserve the root cost and count the child.
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val childId = UUID.randomUUID()
        repo.linkParentToChild(rootId, childId)
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25))
        repo.save(record(childId, totalTokens = 200L, cost = null))

        val agg = repo.aggregateByCaseTree(rootId)
        agg.totalTokens shouldBe 300L // tokens still sum
        agg.cost shouldBe 0.25         // known-cost lower bound is preserved
        agg.unknownCostCount shouldBe 1L
    }

    "aggregateByCaseTree does not include records from unrelated cases" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val unrelatedId = UUID.randomUUID()
        repo.save(record(rootId, totalTokens = 100L))
        repo.save(record(unrelatedId, totalTokens = 999L))

        val agg = repo.aggregateByCaseTree(rootId)
        agg.totalTokens shouldBe 100L
        agg.recordCount shouldBe 1L
    }

    // =========================================================================
    // aggregateByUser
    // =========================================================================

    "aggregateByUser returns EMPTY when no records match" {
        val repo = InMemoryUsageRecordRepository()
        val from = Instant.parse("2024-01-01T00:00:00Z")
        val to = Instant.parse("2024-12-31T23:59:59Z")
        repo.aggregateByUser(userId, nsId, from, to) shouldBe UsageAggregate.EMPTY
    }

    "aggregateByUser sums records within the time window" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        val t1 = Instant.parse("2024-06-01T10:00:00Z")
        val t2 = Instant.parse("2024-06-15T10:00:00Z")
        repo.save(record(caseId, totalTokens = 100L, cost = 0.25, userId = userId, timestamp = t1))
        repo.save(record(caseId, totalTokens = 200L, cost = 0.50, userId = userId, timestamp = t2))

        val from = Instant.parse("2024-06-01T00:00:00Z")
        val to = Instant.parse("2024-06-30T23:59:59Z")
        val agg = repo.aggregateByUser(userId, nsId, from, to)
        agg.totalTokens shouldBe 300L
        agg.cost shouldBe 0.75
    }

    "aggregateByUser excludes records outside the time window" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        val inside = Instant.parse("2024-06-15T10:00:00Z")
        val outside = Instant.parse("2024-07-15T10:00:00Z")
        repo.save(record(caseId, totalTokens = 100L, userId = userId, timestamp = inside))
        repo.save(record(caseId, totalTokens = 999L, userId = userId, timestamp = outside))

        val from = Instant.parse("2024-06-01T00:00:00Z")
        val to = Instant.parse("2024-06-30T23:59:59Z")
        val agg = repo.aggregateByUser(userId, nsId, from, to)
        agg.totalTokens shouldBe 100L
        agg.recordCount shouldBe 1L
    }

    // =========================================================================
    // aggregateByAgent
    // =========================================================================

    "aggregateByAgent groups by agent name" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        val ts = Instant.now()
        repo.save(record(caseId, agentName = "alpha", totalTokens = 100L, cost = 0.25, timestamp = ts))
        repo.save(record(caseId, agentName = "alpha", totalTokens = 200L, cost = 0.50, timestamp = ts))
        repo.save(record(caseId, agentName = "beta", totalTokens = 50L, cost = 0.125, timestamp = ts))

        val from = ts.minusSeconds(1)
        val to = ts.plusSeconds(1)
        val results = repo.aggregateByAgent(nsId, from, to)
        results shouldHaveSize 2
        val alpha = results.find { it.key == "alpha" }
        alpha shouldNotBe null
        alpha!!.aggregate.totalTokens shouldBe 300L
        alpha.aggregate.cost shouldBe 0.75
        val beta = results.find { it.key == "beta" }
        beta!!.aggregate.totalTokens shouldBe 50L
    }

    "aggregateByAgent returns groups ordered by totalTokens descending" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        val ts = Instant.now()
        repo.save(record(caseId, agentName = "low", totalTokens = 50L, timestamp = ts))
        repo.save(record(caseId, agentName = "high", totalTokens = 300L, timestamp = ts))
        repo.save(record(caseId, agentName = "mid", totalTokens = 150L, timestamp = ts))

        val from = ts.minusSeconds(1)
        val to = ts.plusSeconds(1)
        val results = repo.aggregateByAgent(nsId, from, to)
        results.map { it.key } shouldBe listOf("high", "mid", "low")
    }

    "aggregateByAgent preserves known cost and counts unknown costs per group" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        val ts = Instant.now()
        repo.save(record(caseId, agentName = "alpha", totalTokens = 100L, cost = 0.25, timestamp = ts))
        repo.save(record(caseId, agentName = "alpha", totalTokens = 200L, cost = null, timestamp = ts))

        val from = ts.minusSeconds(1)
        val to = ts.plusSeconds(1)
        val results = repo.aggregateByAgent(nsId, from, to)
        results shouldHaveSize 1
        val alpha = results.first()
        alpha.aggregate.totalTokens shouldBe 300L // tokens sum normally
        alpha.aggregate.cost shouldBe 0.25
        alpha.aggregate.unknownCostCount shouldBe 1L
    }

    // =========================================================================
    // aggregateByModel
    // =========================================================================

    "aggregateByModel returns groups ordered by totalTokens descending" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        val ts = Instant.now()
        repo.save(record(caseId, apiModelName = "gpt-4", totalTokens = 100L, timestamp = ts))
        repo.save(record(caseId, apiModelName = "claude-3", totalTokens = 500L, timestamp = ts))
        repo.save(record(caseId, apiModelName = null, totalTokens = 50L, timestamp = ts))

        val from = ts.minusSeconds(1)
        val to = ts.plusSeconds(1)
        val results = repo.aggregateByModel(nsId, from, to)
        results.map { it.key } shouldBe listOf("claude-3", "gpt-4", "unknown")
    }

    "aggregateByModel groups by model name and falls back to 'unknown' for null" {
        val repo = InMemoryUsageRecordRepository()
        val caseId = UUID.randomUUID()
        val ts = Instant.now()
        repo.save(record(caseId, apiModelName = "gpt-4", totalTokens = 100L, cost = 0.25, timestamp = ts))
        repo.save(record(caseId, apiModelName = null, totalTokens = 50L, cost = 0.125, timestamp = ts))

        val from = ts.minusSeconds(1)
        val to = ts.plusSeconds(1)
        val results = repo.aggregateByModel(nsId, from, to)
        results shouldHaveSize 2
        results.find { it.key == "gpt-4" } shouldNotBe null
        results.find { it.key == "unknown" } shouldNotBe null
    }

    // =========================================================================
    // sumCostByCaseTreeSince
    // =========================================================================

    "sumCostByCaseTreeSince returns null when no records exist" {
        val repo = InMemoryUsageRecordRepository()
        repo.sumCostByCaseTreeSince(UUID.randomUUID(), Instant.now()) shouldBe null
    }

    "sumCostByCaseTreeSince sums costs for root and descendants since the given instant" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val childId = UUID.randomUUID()
        repo.linkParentToChild(rootId, childId)
        val since = Instant.parse("2025-01-01T10:00:00Z")
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25, timestamp = Instant.parse("2025-01-01T10:00:00Z")))
        repo.save(record(childId, totalTokens = 200L, cost = 0.50, timestamp = Instant.parse("2025-01-01T10:05:00Z")))

        repo.sumCostByCaseTreeSince(rootId, since) shouldBe UsageCostAggregate(0.75, 0L)
    }

    "sumCostByCaseTreeSince excludes records before the since instant" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val since = Instant.parse("2025-01-01T10:00:00Z")
        // before since — must be excluded
        repo.save(record(rootId, totalTokens = 999L, cost = 9.99, timestamp = Instant.parse("2025-01-01T09:59:59Z")))
        // at exactly since — must be included (inclusive bound)
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25, timestamp = since))

        repo.sumCostByCaseTreeSince(rootId, since) shouldBe UsageCostAggregate(0.25, 0L)
    }

    "sumCostByCaseTreeSince preserves known cost and counts unknown costs" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val since = Instant.parse("2025-01-01T10:00:00Z")
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25, timestamp = since))
        repo.save(record(rootId, totalTokens = 200L, cost = null, timestamp = since))

        repo.sumCostByCaseTreeSince(rootId, since) shouldBe UsageCostAggregate(0.25, 1L)
    }

    "sumCostByCaseTreeSince does not include records from unrelated cases" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val unrelatedId = UUID.randomUUID()
        val since = Instant.parse("2025-01-01T10:00:00Z")
        repo.save(record(rootId, totalTokens = 100L, cost = 0.25, timestamp = since))
        repo.save(record(unrelatedId, totalTokens = 999L, cost = 9.99, timestamp = since))

        repo.sumCostByCaseTreeSince(rootId, since) shouldBe UsageCostAggregate(0.25, 0L)
    }

    "sumCostByCaseTreeSince sums the cost split over root and child, records without a split count as 0" {
        val repo = InMemoryUsageRecordRepository()
        val rootId = UUID.randomUUID()
        val childId = UUID.randomUUID()
        repo.linkParentToChild(rootId, childId)
        val since = Instant.parse("2025-01-01T10:00:00Z")
        repo.save(record(rootId, cost = 0.5, inputCost = 0.25, outputCost = 0.125, cacheCost = 0.125, timestamp = since))
        repo.save(record(childId, cost = 0.25, inputCost = 0.125, outputCost = 0.0625, cacheCost = 0.0625, timestamp = since))
        // Written before the split existed: its cost counts, its split is not attributed.
        repo.save(record(childId, cost = 1.0, timestamp = since))

        repo.sumCostByCaseTreeSince(rootId, since) shouldBe
            UsageCostAggregate(
                cost = 1.75,
                unknownCostCount = 0L,
                inputCost = 0.375,
                outputCost = 0.1875,
                cacheCost = 0.1875,
            )
    }

    "UsageRecord.fromLlmUsage stores the cost split, and nothing without one" {
        val llm = io.whozoss.agentos.sdk.usage.LlmUsage(totalTokens = 10, estimatedCostUsd = 0.5)
        val withSplit =
            UsageRecord.fromLlmUsage(
                llm, nsId, UUID.randomUUID(), "agent", UsageOutcome.COMPLETED,
                costSplit = io.whozoss.agentos.chat.CostSplit(0.25, 0.125, 0.125),
            )
        withSplit.inputCost shouldBe 0.25
        withSplit.outputCost shouldBe 0.125
        withSplit.cacheCost shouldBe 0.125

        val withoutSplit = UsageRecord.fromLlmUsage(llm, nsId, UUID.randomUUID(), "agent", UsageOutcome.COMPLETED)
        withoutSplit.inputCost shouldBe null
        withoutSplit.outputCost shouldBe null
        withoutSplit.cacheCost shouldBe null
    }
})
