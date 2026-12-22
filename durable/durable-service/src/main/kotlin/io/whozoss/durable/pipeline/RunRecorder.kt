package io.whozoss.durable.pipeline

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.RunOrigin
import io.whozoss.durable.domain.RunOutcome
import io.whozoss.durable.domain.RunRecord
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.domain.factoryNamespaceId
import io.whozoss.durable.factory.FactoryAttempt
import io.whozoss.durable.factory.FactoryRunCost
import io.whozoss.durable.factory.FactorySupervision
import io.whozoss.durable.github.PullRequestReader
import io.whozoss.durable.store.RunRecordRepository
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/**
 * Writes the frozen [RunRecord] of every finished Factory execution a watch knows (docs/activity-metrics-design.md § 5). Called at the end of each
 * sweep with the items of the watch: it is also the catch-up of past runs, since every finished item without a record gets one, a few per sweep.
 *
 * Two kinds of items lead to a record, both keyed by the Factory id of the execution:
 * - an item of a Factory executions watch (`FACTORY_RUNS`) whose execution is over: origin FACTORY, nothing known "before the run";
 * - an item durable launched a workflow for (FIX watch) once that workflow opened a PR or failed: origin DURABLE, with the item's history. When a
 *   FACTORY record of the same execution exists already, only the "before the run" part is added to it (no Factory read).
 *
 * Read only on Factory, bounded by `durable.activity.max-records-per-sweep`; anything that cannot be read is null and named in `missing`, never 0.
 * A failure here never fails the sweep (the caller logs it).
 */
@Service
class RunRecorder(
    properties: DurableProperties,
    private val records: RunRecordRepository,
    private val factory: FactorySupervision,
    private val clock: Clock,
    /** Follows the PR of a recorded run until it closes (lot 2); null = PRs are not followed (fixtures, or no GitHub). */
    private val pullRequests: PullRequestReader? = null,
) {
    private val props = properties.activity

    /** Records what finished; returns how many records were written or completed. */
    fun recordFinished(watch: Watch, items: List<WorkItem>): Int {
        if (!props.enabled) return 0
        var budget = props.maxRecordsPerSweep
        var written = 0
        for (item in items) {
            val finished = finishedOf(watch, item) ?: continue
            val existing = records.find(finished.key)
            when {
                existing == null -> {
                    if (budget <= 0) continue
                    budget--
                    if (records.insert(build(finished))) written++
                }
                finished.origin == RunOrigin.DURABLE && existing.origin == RunOrigin.FACTORY -> {
                    records.replace(withItem(existing, finished))
                    written++
                }
            }
        }
        if (budget <= 0) logger.info { "[Activity] record budget spent for watch ${watch.id}: the other finished runs are recorded by the next sweeps" }
        return written + followPullRequests(watch, items)
    }

    /**
     * Reads in GitHub the PR of each recorded run whose PR is not closed yet, at most once per `pull-request-recheck-minutes` and
     * `max-pull-request-reads-per-sweep` per sweep. Once closed (merged or abandoned) the PR part is frozen and never read again. A read that
     * fails keeps what was known and names `pullRequest` in `missing` (removed by the next good read).
     */
    private fun followPullRequests(watch: Watch, items: List<WorkItem>): Int {
        val reader = pullRequests ?: return 0
        val now = clock.instant()
        val recheck = java.time.Duration.ofMinutes(props.pullRequestRecheckMinutes.coerceAtLeast(1))
        var budget = props.maxPullRequestReadsPerSweep
        var updated = 0
        for (item in items) {
            if (budget <= 0) break
            val url = item.pullRequestUrl ?: continue
            val key = item.workflowId ?: continue
            val record = records.find(key) ?: continue
            if (record.prClosedAt != null || record.merged == true) continue
            if (record.prCheckedAt != null && record.prCheckedAt.plus(recheck) > now) continue
            budget--
            val next = runCatching { reader.read(watch, url) }
                .map { facts ->
                    if (facts == null) {
                        record.copy(pullRequestUrl = url, prCheckedAt = now, missing = (record.missing + "pullRequest (not a known GitHub URL)").distinct())
                    } else {
                        record.copy(
                            pullRequestUrl = url,
                            prOpenedAt = facts.openedAt ?: record.prOpenedAt,
                            prClosedAt = facts.closedAt?.takeIf { facts.closed || facts.merged },
                            merged = if (facts.closed || facts.merged) facts.merged else null,
                            firstReviewAt = facts.firstReviewAt,
                            reviews = facts.reviews,
                            changesRequested = facts.changesRequested,
                            commits = facts.commits,
                            humanCommits = facts.humanCommits,
                            additions = facts.additions,
                            deletions = facts.deletions,
                            changedFiles = facts.changedFiles,
                            prCheckedAt = now,
                            missing = (record.missing.filterNot { it.startsWith("pullRequest") || it.startsWith("reviews") || it.startsWith("commit") } +
                                facts.missing).distinct(),
                        )
                    }
                }
                .getOrElse {
                    logger.warn { "[Activity] pull request $url not read: ${it.message}" }
                    record.copy(prCheckedAt = now, missing = (record.missing + "pullRequest").distinct())
                }
            records.replace(next)
            updated++
        }
        return updated
    }

    /** What a finished execution is, from the item alone (no I/O); null while it runs or when the item has none. */
    private fun finishedOf(watch: Watch, item: WorkItem): Finished? {
        // History a baseline recorded is silent for good: no record, so no read of Factory for it.
        if (item.status == IncidentStatus.BASELINE) return null
        if (item.sourceKind == SourceKind.FACTORY_RUNS) {
            val key = item.attributes[FactoryRunState.FACTORY_ID]?.toString()?.takeIf { it.isNotBlank() } ?: return null
            val outcome = when (item.attributes[RunState.STATE]?.toString()) {
                RunState.Kind.FAILURE.name -> RunOutcome.FAILED
                RunState.Kind.SUCCESS.name -> RunOutcome.COMPLETED
                RunState.Kind.OTHER.name -> RunOutcome.CANCELLED
                else -> return null
            }
            return Finished(
                key = key,
                kind = item.attributes[FactoryRunState.KIND]?.toString() ?: "workflow",
                namespace = item.attributes["namespace"]?.toString() ?: watch.factoryNamespaceId,
                origin = RunOrigin.FACTORY,
                outcome = outcome,
                item = item,
                watch = watch,
                failure = item.attributes[FactoryRunState.FAILURE_NOTE]?.toString(),
            )
        }
        val workflowId = item.workflowId ?: return null
        val outcome = when {
            item.pullRequestUrl != null || item.status == IncidentStatus.IN_REVIEW -> RunOutcome.PULL_REQUEST
            item.status == IncidentStatus.FAILED -> RunOutcome.FAILED
            item.status in setOf(IncidentStatus.RESOLVED, IncidentStatus.DONE) -> RunOutcome.COMPLETED
            else -> return null
        }
        return Finished(
            key = workflowId,
            kind = "workflow",
            namespace = watch.factoryNamespaceId,
            origin = RunOrigin.DURABLE,
            outcome = outcome,
            item = item,
            watch = watch,
            failure = item.attributes["workflowFailureReason"]?.toString(),
        )
    }

    private fun build(f: Finished): RunRecord {
        val missing = mutableListOf<String>()
        val ids = if (f.kind == "run") {
            runCatching { factory.getRun(f.namespace, f.key).fragments.map { it.fragmentId } }
                .onFailure { missing += "fragments" }.getOrDefault(emptyList())
        } else {
            listOf(f.key)
        }
        val attempts = mutableListOf<FactoryAttempt>()
        var attemptsRead = ids.isNotEmpty()
        for (id in ids) {
            runCatching { factory.attempts(f.namespace, id) }
                .onSuccess { read -> attempts += read.items; if (read.truncated) missing += "attempts (truncated)" }
                .onFailure { attemptsRead = false }
        }
        if (!attemptsRead) missing += "attempts"
        val costs = ids.map { id -> runCatching { factory.cost(f.namespace, id) }.getOrNull() }
        val cost = if (costs.isEmpty() || costs.any { it == null }) null else costs.filterNotNull()
        if (cost == null || cost.any { it.costUsd == null }) missing += "cost"

        fun sumOrNull(values: List<Long?>): Long? = if (!attemptsRead || values.any { it == null }) null else values.sumOf { it!! }
        val base = RunRecord(
            key = f.key,
            kind = f.kind,
            workflowType = f.item.attributes[FactoryRunState.TYPE]?.toString() ?: f.watch.actions.workflowType.takeIf { f.origin == RunOrigin.DURABLE },
            namespace = f.namespace,
            workstream = f.item.attributes[FactoryRunState.WORKSTREAM]?.toString(),
            origin = RunOrigin.FACTORY,
            watchId = f.watch.id,
            outcome = f.outcome,
            runStartedAt = attempts.mapNotNull { it.startedAt }.minOrNull(),
            runEndedAt = attempts.mapNotNull { it.completedAt }.maxOrNull(),
            agentActiveMs = sumOrNull(attempts.map { it.activeDurationMs }),
            humanWaitMs = sumOrNull(attempts.map { it.waitingDurationMs }),
            agentAttempts = attempts.size.takeIf { attemptsRead },
            retries = attempts.count { it.attemptNumber > 1 }.takeIf { attemptsRead },
            failureCode = attempts.lastOrNull { it.failureCode != null }?.failureCode,
            failureCause = f.failure?.let { RunSequencingService.dataLine(Scrubber.scrub(it), FAILURE_CHARS) }?.takeIf { it.isNotEmpty() },
            costUsd = cost?.mapNotNull { it.costUsd }?.takeIf { it.size == cost.size }?.sum(),
            unknownCostCount = cost?.sumOfOrNull { it.unknownCostCount },
            tokensIn = cost?.sumOfOrNull { it.inputTokens },
            tokensOut = cost?.sumOfOrNull { it.outputTokens },
            tokensCached = cost?.sumOfOrNull { it.cacheReadTokens },
            recordedAt = clock.instant(),
            missing = missing.distinct(),
        )
        return if (f.origin == RunOrigin.DURABLE) withItem(base, f) else base
    }

    /** Adds the part "before the run", known from the item durable launched the run for. */
    private fun withItem(record: RunRecord, f: Finished): RunRecord {
        val item = f.item
        fun firstAt(status: IncidentStatus): Instant? = item.history.firstOrNull { it.status == status }?.at
        return record.copy(
            origin = RunOrigin.DURABLE,
            watchId = f.watch.id,
            itemId = item.id,
            source = item.sourceKind,
            category = item.category,
            critical = item.critical,
            jiraKey = item.jiraKey,
            attempt = item.reopenCount + 1,
            detectedAt = item.createdAt,
            ticketedAt = firstAt(IncidentStatus.TICKETED) ?: item.createdAt.takeIf { item.sourceKind == SourceKind.JIRA },
            pullRequestUrl = item.pullRequestUrl,
            prOpenedAt = item.history.lastOrNull { it.status == IncidentStatus.IN_REVIEW }?.at,
            workflowType = record.workflowType ?: f.watch.actions.workflowType,
            failureCause = record.failureCause
                ?: f.failure?.let { RunSequencingService.dataLine(Scrubber.scrub(it), FAILURE_CHARS) }?.takeIf { it.isNotEmpty() },
        )
    }

    private fun List<FactoryRunCost>.sumOfOrNull(field: (FactoryRunCost) -> Long?): Long? =
        map(field).takeIf { values -> values.none { it == null } }?.sumOf { it!! }

    private data class Finished(
        val key: String,
        val kind: String,
        val namespace: String,
        val origin: RunOrigin,
        val outcome: RunOutcome,
        val item: WorkItem,
        val watch: Watch,
        val failure: String?,
    )

    companion object : KLogging() {
        private const val FAILURE_CHARS = 300
    }
}
