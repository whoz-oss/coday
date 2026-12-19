package io.whozoss.durable.pipeline

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.RunOutcome
import io.whozoss.durable.domain.RunRecord
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.RunRecordRepository
import io.whozoss.durable.store.WatchRepository
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters

/** The figures of one period, computed from the frozen [RunRecord]s (and the items, for the tickets durable created). */
data class ActivityPeriod(
    val from: Instant,
    val to: Instant,
    val runs: Int,
    val byOutcome: Map<RunOutcome, Int>,
    /** Runs launched by durable / only seen in Factory. */
    val launchedByDurable: Int,
    val pullRequests: Int,
    val ticketsCreated: Int,
    val agentActiveMedianMs: Long?,
    val humanWaitMedianMs: Long?,
    /** Runs whose durations are known (the medians are computed on them). */
    val timingKnown: Int,
    val costUsd: Double,
    /** Runs whose cost is known (the total is a lower bound when it is below [runs]). */
    val costKnown: Int,
    /** Total cost of the period divided by its pull requests (failed runs included); null without PR or without a known cost. */
    val costPerPullRequest: Double?,
    val topFailures: List<FailureGroup>,
    val incomplete: Int,
    /** PRs (of the runs of the period) merged / closed without merge / still open, as last read in GitHub. */
    val pullRequestsMerged: Int = 0,
    val pullRequestsAbandoned: Int = 0,
    val pullRequestsOpen: Int = 0,
    /** Merged PRs nobody but the agent committed to, among the merged PRs whose commits are known. */
    val mergedWithoutHumanCommit: Int = 0,
    val mergedCommitsKnown: Int = 0,
    val prToFirstReviewMedianMs: Long? = null,
    val prToMergeMedianMs: Long? = null,
    /** Detection (durable runs) to merge. */
    val endToEndMedianMs: Long? = null,
    val stages: List<StageStat> = emptyList(),
)

data class FailureGroup(val cause: String, val runs: Int, val costUsd: Double)

/**
 * Time spent in one stage of the chain (docs/activity-metrics-design.md § 6.2), over the runs of the period where both ends are known: median and
 * 90th percentile (the mean would hide the items stuck for days). [count] says on how many runs it is computed.
 */
data class StageStat(val stage: String, val label: String, val medianMs: Long?, val p90Ms: Long?, val count: Int)

/** One week of the trend (Monday 00:00 UTC). */
data class WeekPoint(
    val from: Instant,
    val runs: Int,
    val failed: Int,
    val pullRequests: Int,
    val merged: Int,
    val costUsd: Double,
    val costKnown: Int,
)

/**
 * The activity figures (docs/activity-metrics-design.md § 6 to 8): per period, a CSV export of the records, and the weekly digest. Pure reads,
 * except [sendDigest], which posts one Slack message and only when `durable.activity.digest-channel` is set (blank = preview only).
 *
 * Who sends the digest: durable itself, in code (same figures every time, no model). What triggers it weekly is outside this class (durable has
 * no timer of its own): a weekly AgentOS ScheduledPrompt, or anything that calls the route, once Slack is connected.
 */
@Service
class ActivityService(
    properties: DurableProperties,
    private val records: RunRecordRepository,
    private val watches: WatchRepository,
    private val incidents: IncidentRepository,
    private val notifier: Notifier,
    private val clock: Clock,
) {
    private val props = properties.activity

    fun records(from: Instant, to: Instant): List<RunRecord> = records.findEndedBetween(from, to, MAX_RECORDS)

    fun period(from: Instant, to: Instant): ActivityPeriod {
        val runs = records(from, to)
        val timed = runs.filter { it.agentActiveMs != null && it.humanWaitMs != null }
        val priced = runs.filter { it.costUsd != null }
        val cost = priced.sumOf { it.costUsd!! }
        val prs = runs.count { it.outcome == RunOutcome.PULL_REQUEST }
        return ActivityPeriod(
            from = from,
            to = to,
            runs = runs.size,
            byOutcome = RunOutcome.entries.associateWith { o -> runs.count { it.outcome == o } }.filterValues { it > 0 },
            launchedByDurable = runs.count { it.origin == io.whozoss.durable.domain.RunOrigin.DURABLE },
            pullRequests = prs,
            ticketsCreated = ticketsCreated(from, to),
            agentActiveMedianMs = median(timed.map { it.agentActiveMs!! }),
            humanWaitMedianMs = median(timed.map { it.humanWaitMs!! }),
            timingKnown = timed.size,
            costUsd = cost,
            costKnown = priced.size,
            costPerPullRequest = if (prs > 0 && priced.isNotEmpty()) cost / prs else null,
            topFailures = failureGroups(runs.filter { it.outcome == RunOutcome.FAILED }),
            incomplete = runs.count { !it.complete },
            pullRequestsMerged = mergedRuns(runs).size,
            pullRequestsAbandoned = runs.count { it.merged == false },
            pullRequestsOpen = runs.count { it.outcome == RunOutcome.PULL_REQUEST && it.merged == null },
            mergedWithoutHumanCommit = mergedRuns(runs).count { it.humanCommits == 0 },
            mergedCommitsKnown = mergedRuns(runs).count { it.humanCommits != null },
            prToFirstReviewMedianMs = median(runs.mapNotNull { r -> between(r.prOpenedAt, r.firstReviewAt) }),
            prToMergeMedianMs = median(mergedRuns(runs).mapNotNull { r -> between(r.prOpenedAt, r.prClosedAt) }),
            endToEndMedianMs = median(mergedRuns(runs).mapNotNull { r -> between(r.detectedAt, r.prClosedAt) }),
            stages = stages(runs),
        )
    }

    /** The last [count] ISO weeks up to the one containing now, oldest first. */
    fun weekly(count: Int): List<WeekPoint> {
        val (currentFrom, _) = weekOf(clock.instant())
        return (count - 1 downTo 0).map { back ->
            val from = currentFrom.minus(Duration.ofDays(7L * back))
            val runs = records(from, from.plus(Duration.ofDays(7)))
            val priced = runs.filter { it.costUsd != null }
            WeekPoint(
                from = from,
                runs = runs.size,
                failed = runs.count { it.outcome == RunOutcome.FAILED },
                pullRequests = runs.count { it.outcome == RunOutcome.PULL_REQUEST },
                merged = runs.count { it.merged == true },
                costUsd = priced.sumOf { it.costUsd!! },
                costKnown = priced.size,
            )
        }
    }

    private fun stages(runs: List<RunRecord>): List<StageStat> {
        fun stat(stage: String, label: String, values: List<Long>) = StageStat(stage, label, median(values), percentile(values, 90), values.size)
        val merged = mergedRuns(runs)
        return listOf(
            stat("detection-to-ticket", "Detection → ticket", runs.mapNotNull { between(it.detectedAt, it.ticketedAt) }),
            stat("ticket-to-run", "Ticket → run started", runs.mapNotNull { between(it.ticketedAt, it.runStartedAt) }),
            stat("run-agent", "Run: agent working", runs.mapNotNull { it.agentActiveMs }),
            stat("run-human-wait", "Run: waiting for a human", runs.mapNotNull { it.humanWaitMs }),
            stat("pr-to-first-review", "PR opened → first review", runs.mapNotNull { between(it.prOpenedAt, it.firstReviewAt) }),
            stat("review-to-merge", "First review → merged", merged.mapNotNull { between(it.firstReviewAt, it.prClosedAt) }),
            stat("end-to-end", "Detection → merged (end to end)", merged.mapNotNull { between(it.detectedAt, it.prClosedAt) }),
        )
    }

    private fun mergedRuns(runs: List<RunRecord>) = runs.filter { it.merged == true }

    private fun between(from: Instant?, to: Instant?): Long? =
        if (from == null || to == null || to < from) null else Duration.between(from, to).toMillis()

    /** The ISO week (Monday 00:00 UTC) containing [at]. */
    fun weekOf(at: Instant): Pair<Instant, Instant> {
        val monday = at.atZone(ZoneOffset.UTC).toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val from = monday.atStartOfDay(ZoneOffset.UTC).toInstant()
        return from to from.plus(Duration.ofDays(7))
    }

    /** The digest of the last complete week (or of the week containing [at]), compared with the week before. English, like the cockpit. */
    fun digest(at: Instant = clock.instant().minus(Duration.ofDays(7))): String {
        val (from, to) = weekOf(at)
        val week = period(from, to)
        val before = period(from.minus(Duration.ofDays(7)), from)
        val number = from.atZone(ZoneOffset.UTC).get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        return buildString {
            append("*coday-durable · week $number*")
            append(" · ${week.runs} Factory runs (${trend(week.runs, before.runs)})")
            append(" · ${week.pullRequests} PRs opened (${trend(week.pullRequests, before.pullRequests)})")
            appendLine(" · ${week.ticketsCreated} tickets created")
            val outcomes = week.byOutcome.entries.joinToString(", ") { (o, n) -> "$n ${o.name.lowercase().replace('_', ' ')}" }
            if (outcomes.isNotEmpty()) appendLine("Outcomes: $outcomes")
            if (week.pullRequestsMerged + week.pullRequestsAbandoned + week.pullRequestsOpen > 0) {
                append("PRs: ${week.pullRequestsMerged} merged, ${week.pullRequestsAbandoned} closed without merge, ${week.pullRequestsOpen} still open")
                if (week.mergedCommitsKnown > 0) append(" · ${week.mergedWithoutHumanCommit} of ${week.mergedCommitsKnown} merged without a human commit")
                appendLine()
            }
            if (week.prToFirstReviewMedianMs != null || week.prToMergeMedianMs != null) {
                appendLine(
                    "Median PR: first review after ${duration(week.prToFirstReviewMedianMs)}, merged after ${duration(week.prToMergeMedianMs)}" +
                        (week.endToEndMedianMs?.let { " · detection to merge ${duration(it)}" } ?: ""),
                )
            }
            if (week.timingKnown > 0) {
                appendLine(
                    "Median run: agent working ${duration(week.agentActiveMedianMs)}, waiting for a human ${duration(week.humanWaitMedianMs)}" +
                        known(week.timingKnown, week.runs),
                )
            }
            if (week.costKnown > 0) {
                append("Cost: $${money(week.costUsd)}")
                week.costPerPullRequest?.let { append(" · $${money(it)} per PR") }
                appendLine(known(week.costKnown, week.runs))
            }
            week.topFailures.firstOrNull()?.let { f ->
                appendLine("Top failure cause: \"${f.cause}\" · ${f.runs} run(s)" + if (f.costUsd > 0) " · $${money(f.costUsd)} spent" else "")
            }
            if (week.incomplete > 0) appendLine("${week.incomplete} record(s) incomplete (something could not be read in Factory).")
            if (week.runs == 0) appendLine("No Factory run finished this week.")
        }.trimEnd()
    }

    /** Posts [digest] to the configured channel. Refused (nothing sent) while no channel is configured. */
    fun sendDigest(at: Instant = clock.instant().minus(Duration.ofDays(7))): Boolean {
        val channel = props.digestChannel.trim()
        check(channel.isNotEmpty()) { "The weekly digest has no Slack channel (durable.activity.digest-channel): preview it, nothing was sent." }
        return notifier.send(channel, digest(at))
    }

    /** The records as CSV (one line per run), for a spreadsheet. Third-party text (failure cause) is quoted. */
    fun csv(from: Instant, to: Instant): String = buildString {
        appendLine(CSV_COLUMNS.joinToString(","))
        for (r in records(from, to)) {
            val values = listOf(
                r.key, r.kind, r.workflowType, r.namespace, r.workstream, r.origin, r.watchId, r.itemId, r.source, r.category, r.critical, r.jiraKey,
                r.attempt, r.detectedAt, r.ticketedAt, r.runStartedAt, r.runEndedAt, r.outcome, r.agentActiveMs, r.humanWaitMs, r.agentAttempts,
                r.retries, r.failureCode, r.failureCause, r.costUsd, r.unknownCostCount, r.tokensIn, r.tokensOut, r.tokensCached, r.pullRequestUrl,
                r.prOpenedAt, r.firstReviewAt, r.prClosedAt, r.merged, r.reviews, r.changesRequested, r.commits, r.humanCommits, r.additions, r.deletions,
                r.changedFiles, r.complete, r.missing.joinToString(";"),
            )
            appendLine(values.joinToString(",") { csvCell(it) })
        }
    }

    /** Tickets durable created itself (an item of a non-Jira source that got a Jira key), by the date it was ticketed. */
    private fun ticketsCreated(from: Instant, to: Instant): Int = watches.findAll().sumOf { w ->
        incidents.findByWatch(w.id).count { item ->
            item.sourceKind != SourceKind.JIRA && item.jiraKey != null &&
                item.history.firstOrNull { it.status == IncidentStatus.TICKETED }?.at?.let { it >= from && it < to } == true
        }
    }

    private fun failureGroups(failed: List<RunRecord>): List<FailureGroup> {
        val groups = mutableListOf<MutableList<RunRecord>>()
        for (r in failed) {
            val cause = r.failureCause ?: r.failureCode ?: "unknown cause"
            val group = groups.firstOrNull { g ->
                RunSequencingService.sameCause(g.first().failureCause ?: g.first().failureCode ?: "unknown cause", cause)
            }
            if (group != null) group += r else groups += mutableListOf(r)
        }
        return groups
            .map { g -> FailureGroup((g.first().failureCause ?: g.first().failureCode ?: "unknown cause").take(120), g.size, g.sumOf { it.costUsd ?: 0.0 }) }
            .sortedWith(compareByDescending<FailureGroup> { it.runs }.thenByDescending { it.costUsd })
            .take(TOP_FAILURES)
    }

    companion object {
        private const val MAX_RECORDS = 5000
        private const val TOP_FAILURES = 5
        private val CSV_COLUMNS = listOf(
            "key", "kind", "workflowType", "namespace", "workstream", "origin", "watchId", "itemId", "source", "category", "critical", "jiraKey",
            "attempt", "detectedAt", "ticketedAt", "runStartedAt", "runEndedAt", "outcome", "agentActiveMs", "humanWaitMs", "agentAttempts",
            "retries", "failureCode", "failureCause", "costUsd", "unknownCostCount", "tokensIn", "tokensOut", "tokensCached", "pullRequestUrl",
            "prOpenedAt", "firstReviewAt", "prClosedAt", "merged", "reviews", "changesRequested", "commits", "humanCommits", "additions", "deletions",
            "changedFiles", "complete", "missing",
        )

        /** Nearest-rank percentile: a value that really occurred, never an interpolation. */
        internal fun percentile(values: List<Long>, p: Int): Long? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val rank = kotlin.math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
            return sorted[rank - 1]
        }

        internal fun median(values: List<Long>): Long? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[mid] else (sorted[mid - 1] + sorted[mid]) / 2
        }

        /** A cell: empty for null; quoted when it holds a separator, a quote or a line break; a leading formula sign is neutralised. */
        internal fun csvCell(value: Any?): String {
            val text = value?.toString() ?: return ""
            val safe = if (text.firstOrNull() in setOf('=', '+', '-', '@')) "'$text" else text
            return if (safe.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
        }

        private fun trend(now: Int, before: Int) = when {
            now > before -> "↑ ${now - before}"
            now < before -> "↓ ${before - now}"
            else -> "="
        }

        private fun known(known: Int, total: Int) = if (known < total) " (known for $known of $total)" else ""

        private fun money(usd: Double) = String.format(java.util.Locale.ROOT, "%.2f", usd)

        internal fun duration(ms: Long?): String {
            if (ms == null) return "?"
            val minutes = ms / 60_000
            return when {
                minutes < 1 -> "<1 min"
                minutes < 60 -> "$minutes min"
                minutes < 48 * 60 -> "${minutes / 60} h ${minutes % 60} min"
                else -> "${minutes / (24 * 60)} d"
            }
        }
    }
}
