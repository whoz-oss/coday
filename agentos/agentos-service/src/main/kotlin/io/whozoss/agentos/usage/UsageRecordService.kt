package io.whozoss.agentos.usage

import java.time.Instant
import java.util.UUID

/**
 * Business-logic contract for [UsageRecord] management.
 */
interface UsageRecordService {
    /** Persist a new [UsageRecord]. */
    fun create(record: UsageRecord): UsageRecord

    /** Find a single record by its id, or null if not found. */
    fun findById(id: UUID): UsageRecord?

    /** Find all records for a given case. */
    fun findByCaseId(caseId: UUID): List<UsageRecord>

    /** Aggregate usage for a single case. */
    fun aggregateByCaseId(caseId: UUID): UsageAggregate

    /** Aggregate usage for a case and all its descendants. */
    fun aggregateByCaseTree(rootCaseId: UUID): UsageAggregate

    /** Aggregate usage for a user in a namespace over a time window. */
    fun aggregateByUser(
        userId: UUID,
        namespaceId: UUID,
        from: Instant,
        to: Instant,
    ): UsageAggregate

    /** Aggregate usage grouped by agent name in a namespace over a time window. */
    fun aggregateByAgent(
        namespaceId: UUID,
        from: Instant,
        to: Instant,
    ): List<UsageAggregateByKey>

    /** Aggregate usage grouped by model name in a namespace over a time window. */
    fun aggregateByModel(
        namespaceId: UUID,
        from: Instant,
        to: Instant,
    ): List<UsageAggregateByKey>

    /** Usage cube cells (UTC day x namespace x user x agent x model) matching [filter]. */
    fun findFacts(filter: UsageAnalyticsFilter): List<UsageFact>

    /**
     * Sum the cost of all active records in the case tree rooted at [rootCaseId],
     * restricted to records with [UsageRecord.timestamp] >= [since].
     *
     * Returns the known cost lower bound and unknown-cost count, or `null` when no records exist.
     */
    fun sumCostByCaseTreeSince(
        rootCaseId: UUID,
        since: Instant,
    ): UsageCostAggregate?
}
