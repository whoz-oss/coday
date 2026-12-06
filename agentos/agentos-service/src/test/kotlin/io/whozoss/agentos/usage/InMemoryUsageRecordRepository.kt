package io.whozoss.agentos.usage

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Test-only in-memory implementation of [UsageRecordRepository]. */
class InMemoryUsageRecordRepository : UsageRecordRepository {
    private val store = ConcurrentHashMap<UUID, UsageRecord>()

    // ---- parent-child links for tree traversal ----
    // Maps parentId -> set of childIds (mirrors the [:PARENT_OF] graph edges)
    private val parentToChildren = ConcurrentHashMap<UUID, MutableSet<UUID>>()

    override fun save(record: UsageRecord): UsageRecord {
        store[record.id] = record
        return record
    }

    override fun findById(id: UUID): UsageRecord? = store[id]?.takeIf { !it.metadata.removed }

    override fun findByCaseId(caseId: UUID): List<UsageRecord> =
        store.values.filter { it.caseId == caseId && !it.metadata.removed }

    fun findAll(): List<UsageRecord> = store.values.toList()

    /**
     * Register a parent-child relationship for [aggregateByCaseTree] traversal.
     * Call this in tests after creating parent and child cases.
     */
    fun linkParentToChild(parentId: UUID, childId: UUID) {
        parentToChildren.getOrPut(parentId) { mutableSetOf() }.add(childId)
    }

    // =========================================================================
    // Aggregation helpers
    // =========================================================================

    override fun aggregateByCaseId(caseId: UUID): UsageAggregate =
        aggregate(store.values.filter { it.caseId == caseId && !it.metadata.removed })

    override fun aggregateByCaseTree(rootCaseId: UUID): UsageAggregate {
        val caseIds = collectSubtree(rootCaseId)
        return aggregate(store.values.filter { it.caseId in caseIds && !it.metadata.removed })
    }

    override fun aggregateByUser(
        userId: UUID,
        namespaceId: UUID,
        from: Instant,
        to: Instant,
    ): UsageAggregate =
        aggregate(
            store.values.filter {
                !it.metadata.removed &&
                    it.userId == userId &&
                    it.namespaceId == namespaceId &&
                    !it.timestamp.isBefore(from) &&
                    !it.timestamp.isAfter(to)
            },
        )

    override fun aggregateByAgent(
        namespaceId: UUID,
        from: Instant,
        to: Instant,
    ): List<UsageAggregateByKey> =
        store.values
            .filter {
                !it.metadata.removed &&
                    it.namespaceId == namespaceId &&
                    !it.timestamp.isBefore(from) &&
                    !it.timestamp.isAfter(to)
            }
            .groupBy { it.agentName }
            .map { (name, records) -> UsageAggregateByKey(key = name, aggregate = aggregate(records)) }
            .sortedByDescending { it.aggregate.totalTokens }

    override fun aggregateByModel(
        namespaceId: UUID,
        from: Instant,
        to: Instant,
    ): List<UsageAggregateByKey> =
        store.values
            .filter {
                !it.metadata.removed &&
                    it.namespaceId == namespaceId &&
                    !it.timestamp.isBefore(from) &&
                    !it.timestamp.isAfter(to)
            }
            .groupBy { it.apiModelName ?: "unknown" }
            .map { (model, records) -> UsageAggregateByKey(key = model, aggregate = aggregate(records)) }
            .sortedByDescending { it.aggregate.totalTokens }

    override fun findFacts(filter: UsageAnalyticsFilter): List<UsageFact> =
        store.values
            .filter {
                !it.metadata.removed &&
                    !it.timestamp.isBefore(filter.from) &&
                    !it.timestamp.isAfter(filter.to) &&
                    (filter.namespaceId == null || it.namespaceId == filter.namespaceId) &&
                    (filter.userId == null || it.userId == filter.userId) &&
                    (filter.agentName == null || it.agentName == filter.agentName) &&
                    (filter.modelName == null || (it.apiModelName ?: "unknown") == filter.modelName)
            }.groupBy {
                listOf(
                    LocalDate.ofInstant(it.timestamp, ZoneOffset.UTC),
                    it.namespaceId,
                    it.userId,
                    it.agentName,
                    it.apiModelName ?: "unknown",
                )
            }.map { (key, records) ->
                UsageFact(
                    day = key[0] as LocalDate,
                    namespaceId = key[1] as UUID,
                    userId = key[2] as UUID?,
                    agentName = key[3] as String,
                    modelName = key[4] as String,
                    aggregate = aggregate(records),
                )
            }

    override fun sumCostByCaseTreeSince(
        rootCaseId: UUID,
        since: Instant,
    ): UsageCostAggregate? {
        val caseIds = collectSubtree(rootCaseId)
        val records = store.values.filter {
            !it.metadata.removed &&
                it.caseId in caseIds &&
                !it.timestamp.isBefore(since)
        }
        if (records.isEmpty()) return null
        return UsageCostAggregate(
            cost = records.mapNotNull { it.cost }.sum(),
            unknownCostCount = records.count { it.cost == null }.toLong(),
            inputCost = records.sumOf { it.inputCost ?: 0.0 },
            outputCost = records.sumOf { it.outputCost ?: 0.0 },
            cacheCost = records.sumOf { it.cacheCost ?: 0.0 },
        )
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    /** Collect [rootId] and all its descendants via the in-memory parent-child map. */
    private fun collectSubtree(rootId: UUID): Set<UUID> {
        val result = mutableSetOf<UUID>()
        val queue = ArrayDeque<UUID>()
        queue.add(rootId)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (result.add(id)) {
                parentToChildren[id]?.forEach { queue.add(it) }
            }
        }
        return result
    }

    /**
     * Reduce a flat list of records into a [UsageAggregate].
     *
     * Known costs are summed as a lower bound; records with unknown cost are counted
     * separately. Token counts always sum normally.
     */
    private fun aggregate(records: List<UsageRecord>): UsageAggregate {
        if (records.isEmpty()) return UsageAggregate.EMPTY
        return UsageAggregate(
            recordCount = records.size.toLong(),
            inputTokens = records.sumOf { it.inputTokens },
            outputTokens = records.sumOf { it.outputTokens },
            cacheReadTokens = records.sumOf { it.cacheReadTokens },
            cacheWriteTokens = records.sumOf { it.cacheWriteTokens },
            totalTokens = records.sumOf { it.totalTokens },
            cost = records.mapNotNull { it.cost }.sum(),
            unknownCostCount = records.count { it.cost == null }.toLong(),
        )
    }
}
