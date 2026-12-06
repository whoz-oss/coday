package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.usage.UsageAggregate
import io.whozoss.agentos.usage.UsageAnalyticsFilter
import io.whozoss.agentos.usage.UsageOutcome
import io.whozoss.agentos.usage.UsageRecord
import io.whozoss.agentos.usage.UsageRecordRepository
import io.whozoss.agentos.usage.UsageSource
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Shared persistence contract tests for [UsageRecordRepository].
 *
 * Covers:
 * - Basic CRUD: save, findById, findByCaseId
 * - Known-cost lower bounds and unknown-cost counts in all aggregation paths
 * - Tree traversal ([:PARENT_OF] edges) for aggregateByCaseTree / sumCostByCaseTreeSince
 * - ORDER BY totalTokens DESC for aggregateByAgent and aggregateByModel
 * - The sumCostByCaseTreeSince Cypher fix (aggregations in WITH, not inside collect)
 *
 * A [Case] (and therefore a [Namespace]) must pre-exist before a [UsageRecord] is saved
 * because [io.whozoss.agentos.usage.Neo4jUsageRecordRepository.save] writes a
 * [:BELONGS_TO] edge from the UsageRecord node to the Case node.
 */
abstract class AbstractUsageRecordPersistenceSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var repo: UsageRecordRepository
    @Autowired lateinit var caseRepo: CaseRepository
    @Autowired lateinit var namespaceRepo: NamespaceRepository
    @Autowired lateinit var driver: Driver

    private fun namespace() = Namespace(metadata = EntityMetadata(), name = "test-ns")

    private fun case(namespaceId: UUID) =
        Case(metadata = EntityMetadata(), namespaceId = namespaceId, status = CaseStatus.CREATED)

    private fun record(
        caseId: UUID,
        namespaceId: UUID,
        agentName: String = "agent",
        apiModelName: String? = "gpt-4",
        inputTokens: Long = 50L,
        outputTokens: Long = 50L,
        totalTokens: Long = 100L,
        cost: Double? = 0.25,
        userId: UUID? = null,
        timestamp: Instant = Instant.now(),
        inputCost: Double? = null,
        outputCost: Double? = null,
        cacheCost: Double? = null,
    ) = UsageRecord(
        metadata = EntityMetadata(),
        namespaceId = namespaceId,
        caseId = caseId,
        userId = userId,
        source = UsageSource.LLM,
        outcome = UsageOutcome.COMPLETED,
        agentName = agentName,
        apiModelName = apiModelName,
        inputTokens = inputTokens,
        outputTokens = outputTokens,
        cacheReadTokens = 0L,
        cacheWriteTokens = 0L,
        totalTokens = totalTokens,
        cost = cost,
        inputCost = inputCost,
        outputCost = outputCost,
        cacheCost = cacheCost,
        timestamp = timestamp,
    )

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        // =====================================================================
        // Basic CRUD
        // =====================================================================

        "save and findById returns the same record" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val saved = repo.save(record(case.id, ns.id))

            val found = repo.findById(saved.id)
            found shouldNotBe null
            found!!.id shouldBe saved.id
            found.caseId shouldBe case.id
            found.agentName shouldBe "agent"
        }

        "findById returns null for unknown id" {
            repo.findById(UUID.randomUUID()) shouldBe null
        }

        "findByCaseId returns all records for a case" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            repo.save(record(case1.id, ns.id))
            repo.save(record(case1.id, ns.id))
            repo.save(record(case2.id, ns.id))

            repo.findByCaseId(case1.id) shouldHaveSize 2
            repo.findByCaseId(case2.id) shouldHaveSize 1
        }

        "findByCaseId returns empty list when no records exist" {
            repo.findByCaseId(UUID.randomUUID()).shouldBeEmpty()
        }

        // =====================================================================
        // aggregateByCaseId
        // =====================================================================

        "aggregateByCaseId returns EMPTY when no records exist" {
            repo.aggregateByCaseId(UUID.randomUUID()) shouldBe UsageAggregate.EMPTY
        }

        "aggregateByCaseId sums tokens and cost" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            repo.save(record(case.id, ns.id, totalTokens = 100L, cost = 0.25))
            repo.save(record(case.id, ns.id, totalTokens = 200L, cost = 0.50))

            val agg = repo.aggregateByCaseId(case.id)
            agg.totalTokens shouldBe 300L
            agg.recordCount shouldBe 2L
            agg.cost!! shouldBe (0.75 plusOrMinus 1e-9)
        }

        "aggregateByCaseId preserves known cost and counts unknown costs" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            repo.save(record(case.id, ns.id, totalTokens = 100L, cost = 0.25))
            repo.save(record(case.id, ns.id, totalTokens = 200L, cost = null))

            val agg = repo.aggregateByCaseId(case.id)
            agg.totalTokens shouldBe 300L
            agg.cost shouldBe 0.25
            agg.unknownCostCount shouldBe 1L
        }

        // =====================================================================
        // aggregateByCaseTree
        // =====================================================================

        "aggregateByCaseTree includes root and descendants" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val child = caseRepo.save(case(ns.id).copy(parentCaseId = root.id))
            caseRepo.linkParentToChild(root.id, child.id)
            repo.save(record(root.id, ns.id, totalTokens = 100L, cost = 0.25))
            repo.save(record(child.id, ns.id, totalTokens = 200L, cost = 0.50))

            val agg = repo.aggregateByCaseTree(root.id)
            agg.totalTokens shouldBe 300L
            agg.recordCount shouldBe 2L
            agg.cost!! shouldBe (0.75 plusOrMinus 1e-9)
        }

        "aggregateByCaseTree preserves known cost and counts unknown descendant costs" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val child = caseRepo.save(case(ns.id).copy(parentCaseId = root.id))
            caseRepo.linkParentToChild(root.id, child.id)
            repo.save(record(root.id, ns.id, totalTokens = 100L, cost = 0.25))
            repo.save(record(child.id, ns.id, totalTokens = 200L, cost = null))

            val agg = repo.aggregateByCaseTree(root.id)
            agg.totalTokens shouldBe 300L
            agg.cost shouldBe 0.25
            agg.unknownCostCount shouldBe 1L
        }

        "aggregateByCaseTree does not include unrelated cases" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val unrelated = caseRepo.save(case(ns.id))
            repo.save(record(root.id, ns.id, totalTokens = 100L, cost = 0.25))
            repo.save(record(unrelated.id, ns.id, totalTokens = 999L, cost = 9.99))

            val agg = repo.aggregateByCaseTree(root.id)
            agg.totalTokens shouldBe 100L
            agg.recordCount shouldBe 1L
        }

        // =====================================================================
        // aggregateByAgent — including ORDER BY
        // =====================================================================

        "aggregateByAgent groups by agent name" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val ts = Instant.now()
            repo.save(record(case.id, ns.id, agentName = "alpha", totalTokens = 100L, cost = 0.25, timestamp = ts))
            repo.save(record(case.id, ns.id, agentName = "alpha", totalTokens = 200L, cost = 0.50, timestamp = ts))
            repo.save(record(case.id, ns.id, agentName = "beta", totalTokens = 50L, cost = 0.125, timestamp = ts))

            val results = repo.aggregateByAgent(ns.id, ts.minusSeconds(1), ts.plusSeconds(1))
            results shouldHaveSize 2
            results.find { it.key == "alpha" }!!.aggregate.totalTokens shouldBe 300L
            results.find { it.key == "beta" }!!.aggregate.totalTokens shouldBe 50L
        }

        "aggregateByAgent returns groups ordered by totalTokens descending" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val ts = Instant.now()
            repo.save(record(case.id, ns.id, agentName = "low", totalTokens = 50L, timestamp = ts))
            repo.save(record(case.id, ns.id, agentName = "high", totalTokens = 300L, timestamp = ts))
            repo.save(record(case.id, ns.id, agentName = "mid", totalTokens = 150L, timestamp = ts))

            val results = repo.aggregateByAgent(ns.id, ts.minusSeconds(1), ts.plusSeconds(1))
            results.map { it.key } shouldBe listOf("high", "mid", "low")
        }

        "aggregateByAgent preserves known cost and counts unknown costs per group" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val ts = Instant.now()
            repo.save(record(case.id, ns.id, agentName = "alpha", totalTokens = 100L, cost = 0.25, timestamp = ts))
            repo.save(record(case.id, ns.id, agentName = "alpha", totalTokens = 200L, cost = null, timestamp = ts))

            val results = repo.aggregateByAgent(ns.id, ts.minusSeconds(1), ts.plusSeconds(1))
            results shouldHaveSize 1
            results.first().aggregate.totalTokens shouldBe 300L
            results.first().aggregate.cost shouldBe 0.25
            results.first().aggregate.unknownCostCount shouldBe 1L
        }

        // =====================================================================
        // aggregateByModel — including ORDER BY
        // =====================================================================

        "aggregateByModel groups by model name with unknown fallback" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val ts = Instant.now()
            repo.save(record(case.id, ns.id, apiModelName = "gpt-4", totalTokens = 100L, timestamp = ts))
            repo.save(record(case.id, ns.id, apiModelName = null, totalTokens = 50L, timestamp = ts))

            val results = repo.aggregateByModel(ns.id, ts.minusSeconds(1), ts.plusSeconds(1))
            results shouldHaveSize 2
            results.find { it.key == "gpt-4" } shouldNotBe null
            results.find { it.key == "unknown" } shouldNotBe null
        }

        "aggregateByModel returns groups ordered by totalTokens descending" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val ts = Instant.now()
            repo.save(record(case.id, ns.id, apiModelName = "gpt-4", totalTokens = 100L, timestamp = ts))
            repo.save(record(case.id, ns.id, apiModelName = "claude-3", totalTokens = 500L, timestamp = ts))
            repo.save(record(case.id, ns.id, apiModelName = null, totalTokens = 50L, timestamp = ts))

            val results = repo.aggregateByModel(ns.id, ts.minusSeconds(1), ts.plusSeconds(1))
            results.map { it.key } shouldBe listOf("claude-3", "gpt-4", "unknown")
        }

        // =====================================================================
        // findFacts — the usage cube behind the analytics dashboards
        // =====================================================================

        "findFacts merges records of the same UTC day and splits records of two UTC days" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val user = UUID.randomUUID()
            val dayOne = Instant.parse("2026-03-10T00:00:01Z")
            repo.save(record(case.id, ns.id, userId = user, totalTokens = 100L, cost = 0.25, timestamp = dayOne))
            repo.save(record(case.id, ns.id, userId = user, totalTokens = 200L, cost = 0.50, timestamp = Instant.parse("2026-03-10T23:59:59Z")))
            repo.save(record(case.id, ns.id, userId = user, totalTokens = 50L, cost = 0.125, timestamp = Instant.parse("2026-03-11T00:00:01Z")))

            val facts = repo.findFacts(UsageAnalyticsFilter(Instant.parse("2026-03-01T00:00:00Z"), Instant.parse("2026-03-31T23:59:59Z")))

            facts shouldHaveSize 2
            val first = facts.first { it.day == LocalDate.parse("2026-03-10") }
            first.aggregate.recordCount shouldBe 2L
            first.aggregate.totalTokens shouldBe 300L
            first.aggregate.cost shouldBe (0.75 plusOrMinus 1e-9)
            first.namespaceId shouldBe ns.id
            first.userId shouldBe user
            facts.first { it.day == LocalDate.parse("2026-03-11") }.aggregate.totalTokens shouldBe 50L
        }

        "findFacts bounds are inclusive" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val from = Instant.parse("2026-03-10T00:00:00Z")
            val to = Instant.parse("2026-03-12T00:00:00Z")
            repo.save(record(case.id, ns.id, totalTokens = 1L, timestamp = from.minusSeconds(1)))
            repo.save(record(case.id, ns.id, totalTokens = 10L, timestamp = from))
            repo.save(record(case.id, ns.id, totalTokens = 100L, timestamp = to))
            repo.save(record(case.id, ns.id, totalTokens = 1000L, timestamp = to.plusSeconds(1)))

            val facts = repo.findFacts(UsageAnalyticsFilter(from, to))

            facts.sumOf { it.aggregate.totalTokens } shouldBe 110L
        }

        "findFacts narrows by namespace, user, agent and model, with unknown for a null model" {
            val nsA = namespaceRepo.save(namespace())
            val nsB = namespaceRepo.save(namespace())
            val caseA = caseRepo.save(case(nsA.id))
            val caseB = caseRepo.save(case(nsB.id))
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val ts = Instant.parse("2026-03-10T10:00:00Z")
            repo.save(record(caseA.id, nsA.id, userId = alice, agentName = "alpha", apiModelName = "gpt-4", totalTokens = 1L, timestamp = ts))
            repo.save(record(caseA.id, nsA.id, userId = bob, agentName = "beta", apiModelName = null, totalTokens = 10L, timestamp = ts))
            repo.save(record(caseB.id, nsB.id, userId = alice, agentName = "alpha", apiModelName = "claude-3", totalTokens = 100L, timestamp = ts))
            val window = UsageAnalyticsFilter(ts.minusSeconds(60), ts.plusSeconds(60))

            repo.findFacts(window).sumOf { it.aggregate.totalTokens } shouldBe 111L
            repo.findFacts(window.copy(namespaceId = nsA.id)).sumOf { it.aggregate.totalTokens } shouldBe 11L
            repo.findFacts(window.copy(userId = alice)).sumOf { it.aggregate.totalTokens } shouldBe 101L
            repo.findFacts(window.copy(agentName = "beta")).sumOf { it.aggregate.totalTokens } shouldBe 10L
            repo.findFacts(window.copy(modelName = "claude-3")).sumOf { it.aggregate.totalTokens } shouldBe 100L
            val unknown = repo.findFacts(window.copy(modelName = "unknown"))
            unknown shouldHaveSize 1
            unknown.first().modelName shouldBe "unknown"
            unknown.first().aggregate.totalTokens shouldBe 10L
        }

        "findFacts excludes soft-deleted records" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val ts = Instant.parse("2026-03-10T10:00:00Z")
            repo.save(record(case.id, ns.id, totalTokens = 100L, timestamp = ts))
            val removed = repo.save(record(case.id, ns.id, totalTokens = 999L, timestamp = ts))
            repo.save(removed.copy(metadata = removed.metadata.markAsRemoved()))

            val facts = repo.findFacts(UsageAnalyticsFilter(ts.minusSeconds(60), ts.plusSeconds(60)))

            facts.sumOf { it.aggregate.totalTokens } shouldBe 100L
        }

        "findFacts keeps the known cost and counts an unknown cost, and maps a missing user to null" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val ts = Instant.parse("2026-03-10T10:00:00Z")
            repo.save(record(case.id, ns.id, userId = null, totalTokens = 100L, cost = 0.25, timestamp = ts))
            repo.save(record(case.id, ns.id, userId = null, totalTokens = 200L, cost = null, timestamp = ts))

            val facts = repo.findFacts(UsageAnalyticsFilter(ts.minusSeconds(60), ts.plusSeconds(60)))

            facts shouldHaveSize 1
            facts.first().userId shouldBe null
            facts.first().aggregate.cost shouldBe 0.25
            facts.first().aggregate.unknownCostCount shouldBe 1L
        }

        "findFacts returns an empty list when nothing matches" {
            repo.findFacts(UsageAnalyticsFilter(Instant.parse("2026-03-01T00:00:00Z"), Instant.parse("2026-03-02T00:00:00Z"))).shouldBeEmpty()
        }

        // =====================================================================
        // sumCostByCaseTreeSince
        // =====================================================================

        "sumCostByCaseTreeSince returns null when no records exist" {
            repo.sumCostByCaseTreeSince(UUID.randomUUID(), Instant.now()) shouldBe null
        }

        "sumCostByCaseTreeSince sums costs for root and descendants" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val child = caseRepo.save(case(ns.id).copy(parentCaseId = root.id))
            caseRepo.linkParentToChild(root.id, child.id)
            val since = Instant.parse("2025-01-01T10:00:00Z")
            repo.save(record(root.id, ns.id, totalTokens = 100L, cost = 0.25, timestamp = since))
            repo.save(record(child.id, ns.id, totalTokens = 200L, cost = 0.50, timestamp = since.plusSeconds(300)))

            val result = repo.sumCostByCaseTreeSince(root.id, since)
            result shouldNotBe null
            result!!.cost shouldBe (0.75 plusOrMinus 1e-9)
            result.unknownCostCount shouldBe 0L
        }

        "sumCostByCaseTreeSince excludes records before the since instant" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val since = Instant.parse("2025-01-01T10:00:00Z")
            // before since — must be excluded
            repo.save(record(root.id, ns.id, totalTokens = 999L, cost = 9.99, timestamp = since.minusSeconds(1)))
            // at exactly since — must be included (inclusive bound)
            repo.save(record(root.id, ns.id, totalTokens = 100L, cost = 0.25, timestamp = since))

            val result = repo.sumCostByCaseTreeSince(root.id, since)
            result shouldNotBe null
            result!!.cost shouldBe (0.25 plusOrMinus 1e-9)
            result.unknownCostCount shouldBe 0L
        }

        "sumCostByCaseTreeSince preserves known cost and counts unknown costs" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val since = Instant.parse("2025-01-01T10:00:00Z")
            repo.save(record(root.id, ns.id, totalTokens = 100L, cost = 0.25, timestamp = since))
            repo.save(record(root.id, ns.id, totalTokens = 200L, cost = null, timestamp = since))

            val result = repo.sumCostByCaseTreeSince(root.id, since)
            result!!.cost shouldBe (0.25 plusOrMinus 1e-9)
            result.unknownCostCount shouldBe 1L
        }

        "sumCostByCaseTreeSince sums the cost split over root and child, records without a split count as 0" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val child = caseRepo.save(case(ns.id).copy(parentCaseId = root.id))
            caseRepo.linkParentToChild(root.id, child.id)
            val since = Instant.parse("2025-01-01T10:00:00Z")
            repo.save(record(root.id, ns.id, cost = 0.5, inputCost = 0.25, outputCost = 0.125, cacheCost = 0.125, timestamp = since))
            repo.save(record(child.id, ns.id, cost = 0.25, inputCost = 0.125, outputCost = 0.0625, cacheCost = 0.0625, timestamp = since))
            // Written before the split existed: its cost counts, its split is not attributed.
            repo.save(record(child.id, ns.id, cost = 1.0, timestamp = since))

            val result = repo.sumCostByCaseTreeSince(root.id, since)
            result shouldNotBe null
            result!!.cost shouldBe (1.75 plusOrMinus 1e-9)
            result.inputCost shouldBe (0.375 plusOrMinus 1e-9)
            result.outputCost shouldBe (0.1875 plusOrMinus 1e-9)
            result.cacheCost shouldBe (0.1875 plusOrMinus 1e-9)
        }

        "a saved record keeps its cost split, null when it has none" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val split = repo.save(record(case.id, ns.id, cost = 0.5, inputCost = 0.25, outputCost = 0.125, cacheCost = 0.125))
            val plain = repo.save(record(case.id, ns.id, cost = 0.5))

            repo.findById(split.id)!!.let {
                it.inputCost shouldBe 0.25
                it.outputCost shouldBe 0.125
                it.cacheCost shouldBe 0.125
            }
            repo.findById(plain.id)!!.let {
                it.inputCost shouldBe null
                it.outputCost shouldBe null
                it.cacheCost shouldBe null
            }
        }

        "sumCostByCaseTreeSince does not include records from unrelated cases" {
            val ns = namespaceRepo.save(namespace())
            val root = caseRepo.save(case(ns.id))
            val unrelated = caseRepo.save(case(ns.id))
            val since = Instant.parse("2025-01-01T10:00:00Z")
            repo.save(record(root.id, ns.id, totalTokens = 100L, cost = 0.25, timestamp = since))
            repo.save(record(unrelated.id, ns.id, totalTokens = 999L, cost = 9.99, timestamp = since))

            val result = repo.sumCostByCaseTreeSince(root.id, since)
            result!!.cost shouldBe (0.25 plusOrMinus 1e-9)
            result.unknownCostCount shouldBe 0L
        }
    }
}
