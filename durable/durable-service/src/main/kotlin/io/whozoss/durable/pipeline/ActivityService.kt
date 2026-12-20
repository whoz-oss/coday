package io.whozoss.durable.pipeline

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.RunOutcome
import io.whozoss.durable.domain.RunRecord
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.store.CheckpointRepository
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.JudgeLedger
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
    /** Where the items detected in the period went (§ 6.1). */
    val funnel: List<FunnelStep> = emptyList(),
    val quality: Quality? = null,
    val costSplit: CostSplit? = null,
)

/**
 * One step of the funnel, over the items durable detected in the period (monitoring-only sources excluded): how many reached it, and among
 * those that reached the step before but not this one, why ([losses], for good) or that they are still on their way ([inProgress]).
 */
data class FunnelStep(val step: String, val label: String, val count: Int, val losses: List<FunnelLoss> = emptyList(), val inProgress: Int = 0)

data class FunnelLoss(val reason: String, val count: Int)

/**
 * What comes back (§ 6.3). Per durable item with a recorded run in the period: a PR at the first attempt, a PR after a failed attempt, only
 * failures so far. [reopened]: items of the period that came back after being resolved. [reviewRoundsMedian]: changes requested per merged PR.
 */
data class Quality(
    val itemsWithRuns: Int,
    val prFirstAttempt: Int,
    val prAfterRetry: Int,
    val failedOnly: Int,
    val reopened: Int,
    val reviewRoundsMedian: Int?,
)

/**
 * Where the money went (§ 6.4): Factory runs (known for [factoryRunsKnown] runs), the judge (from its ledger; null when it cannot tell), and
 * the supervisor, which durable does not measure (its agent runs in AgentOS): always null, said, never zero.
 */
data class CostSplit(
    val factoryRunsUsd: Double,
    val factoryRunsKnown: Int,
    val judgeUsd: Double?,
    val judgeCalls: Int?,
    val supervisorUsd: Double? = null,
    /** Spent on runs that failed: the cost of the failures. */
    val failedRunsUsd: Double,
)

data class FailureGroup(val cause: String, val runs: Int, val costUsd: Double)

/**
 * Time spent in one stage of the chain (docs/activity-metrics-design.md § 6.2), over the runs of the period where both ends are known: median and
 * 90th percentile (the mean would hide the items stuck for days). [count] says on how many runs it is computed.
 */
data class StageStat(
    val stage: String,
    val label: String,
    val medianMs: Long?,
    val p90Ms: Long?,
    val count: Int,
    /** Items in this stage right now, whatever the period; null where durable cannot count them (see [ActivityService.wip]). */
    val wip: Int? = null,
)

/**
 * One finding of the bottleneck view (docs/activity-metrics-design.md § 7), computed by a fixed rule: the same records always give the same
 * finding. [kind]: `SLOWER_STAGE` (the 90th percentile that grew the most), `COSTLY_FAILURE` (the recurring failure cause that cost the most),
 * `HUMAN_WAIT` (the stage where waiting for people weighs the most). [runs]: how many runs it rests on.
 */
data class Finding(val kind: String, val title: String, val detail: String, val runs: Int, val stage: String? = null)

/** At most three findings over the last four weeks, and the rules that had too few runs to say anything. */
data class Bottlenecks(val from: Instant, val to: Instant, val findings: List<Finding>, val notEnoughData: List<String>)

/** What a weekly digest call did: [sent] only when Slack accepted it; [message] says why not otherwise. */
data class DigestSend(val week: String, val sent: Boolean, val alreadySent: Boolean, val message: String)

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
    private val checkpoints: CheckpointRepository,
    private val judgeLedger: JudgeLedger,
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
            funnel = funnel(from, to, runs),
            quality = quality(from, to, runs),
            costSplit = costSplit(from, to, runs),
        )
    }

    /** The items detected in the period, by the date they were created; monitoring sources (Factory executions, GitHub Actions) are not a delivery. */
    private fun cohort(from: Instant, to: Instant) = watches.findAll().flatMap { w ->
        incidents.findByWatch(w.id).filter { it.createdAt >= from && it.createdAt < to && it.sourceKind !in MONITORING && it.status != IncidentStatus.BASELINE }
            .map { w to it }
    }

    private fun funnel(from: Instant, to: Instant, runs: List<RunRecord>): List<FunnelStep> {
        val items = cohort(from, to)
        if (items.isEmpty()) return emptyList()
        val mergedItems = runs.filter { it.merged == true }.mapNotNull { it.itemId }.toSet()
        fun io.whozoss.durable.domain.WorkItem.reached(status: IncidentStatus) = this.status == status || history.any { it.status == status }
        fun io.whozoss.durable.domain.WorkItem.noise() =
            status == IncidentStatus.NOT_CODE || category in setOf(IncidentCategory.NOISE, IncidentCategory.INFRA, IncidentCategory.THIRD_PARTY)

        val kept = items.filter { (_, i) -> !i.noise() && !(i.status == IncidentStatus.MUTED && i.jiraKey == null) }
        val ticketed = kept.filter { (_, i) -> i.jiraKey != null }
        val run = ticketed.filter { (_, i) -> i.workflowId != null || i.reached(IncidentStatus.FIXING) }
        val pr = run.filter { (_, i) -> i.pullRequestUrl != null || i.reached(IncidentStatus.IN_REVIEW) }
        val merged = pr.filter { (_, i) -> i.id in mergedItems }
        fun losses(vararg pairs: Pair<String, Int>) = pairs.filter { it.second > 0 }.map { FunnelLoss(it.first, it.second) }

        val notKept = items - kept.toSet()
        val notTicketed = kept - ticketed.toSet()
        val notRun = ticketed - run.toSet()
        val noPr = run - pr.toSet()
        val notMerged = pr - merged.toSet()
        val closedUnmerged = runs.filter { it.merged == false }.mapNotNull { it.itemId }.toSet()
        return listOf(
            FunnelStep("detected", "Detected", items.size),
            FunnelStep(
                "kept", "Kept by triage", kept.size,
                losses("Noise, infra or third party" to notKept.count { (_, i) -> i.noise() }, "Muted" to notKept.count { (_, i) -> !i.noise() }),
            ),
            FunnelStep(
                "ticketed", "Ticket", ticketed.size,
                losses(
                    "Alert-only watch" to notTicketed.count { (w, _) -> w.actions.mode == WatchMode.ALERT },
                    "Closed before a ticket" to notTicketed.count { (w, i) -> w.actions.mode != WatchMode.ALERT && !i.status.open },
                ),
                inProgress = notTicketed.count { (w, i) -> w.actions.mode != WatchMode.ALERT && i.status.open },
            ),
            FunnelStep(
                "run", "Run started", run.size,
                losses(
                    "Ticket incomplete" to notRun.count { (_, i) -> i.status == IncidentStatus.NEEDS_INFO },
                    "No automatic fix (watch not in FIX)" to notRun.count { (w, i) -> w.actions.mode != WatchMode.FIX && i.status != IncidentStatus.NEEDS_INFO },
                    "Closed before a run" to notRun.count { (w, i) -> w.actions.mode == WatchMode.FIX && !i.status.open },
                ),
                inProgress = notRun.count { (w, i) -> w.actions.mode == WatchMode.FIX && i.status.open && i.status != IncidentStatus.NEEDS_INFO },
            ),
            FunnelStep(
                "pull-request", "Pull request", pr.size,
                losses(
                    "Run failed" to noPr.count { (_, i) -> i.status == IncidentStatus.FAILED },
                    "Closed without a PR" to noPr.count { (_, i) -> !i.status.open && i.status != IncidentStatus.FAILED },
                ),
                inProgress = noPr.count { (_, i) -> i.status.open },
            ),
            FunnelStep(
                "merged", "Merged", merged.size,
                losses("PR closed without merge" to notMerged.count { (_, i) -> i.id in closedUnmerged }),
                inProgress = notMerged.count { (_, i) -> i.id !in closedUnmerged },
            ),
        )
    }

    private fun quality(from: Instant, to: Instant, runs: List<RunRecord>): Quality {
        val byItem = runs.filter { it.itemId != null && it.origin == io.whozoss.durable.domain.RunOrigin.DURABLE }.groupBy { it.itemId!! }
        var first = 0
        var after = 0
        var failedOnly = 0
        byItem.values.forEach { item ->
            val firstPr = item.filter { it.outcome == RunOutcome.PULL_REQUEST }.minByOrNull { it.attempt ?: 1 }
            when {
                firstPr == null -> if (item.any { it.outcome == RunOutcome.FAILED }) failedOnly++
                (firstPr.attempt ?: 1) <= 1 && item.none { it.outcome == RunOutcome.FAILED && (it.attempt ?: 1) < (firstPr.attempt ?: 1) } -> first++
                else -> after++
            }
        }
        return Quality(
            itemsWithRuns = byItem.size,
            prFirstAttempt = first,
            prAfterRetry = after,
            failedOnly = failedOnly,
            reopened = cohort(from, to).count { (_, i) -> i.reopenCount > 0 },
            reviewRoundsMedian = median(mergedRuns(runs).mapNotNull { it.changesRequested?.toLong() })?.toInt(),
        )
    }

    private fun costSplit(from: Instant, to: Instant, runs: List<RunRecord>): CostSplit {
        val priced = runs.filter { it.costUsd != null }
        val judge = runCatching { judgeLedger.usageBetween(from, to) }.getOrNull()
        return CostSplit(
            factoryRunsUsd = priced.sumOf { it.costUsd!! },
            factoryRunsKnown = priced.size,
            judgeUsd = judge?.usd,
            judgeCalls = judge?.calls,
            failedRunsUsd = priced.filter { it.outcome == RunOutcome.FAILED }.sumOf { it.costUsd!! },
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
        val wip = wip()
        return stageValues(runs).map { (stage, label, values) ->
            StageStat(stage, label, median(values), percentile(values, 90), values.size, wip[stage])
        }
    }

    /** The duration of each stage on each run where both ends are known (§ 6.2), end to end last. */
    private fun stageValues(runs: List<RunRecord>): List<Triple<String, String, List<Long>>> {
        val merged = mergedRuns(runs)
        return listOf(
            Triple("detection-to-ticket", "Detection → ticket", runs.mapNotNull { between(it.detectedAt, it.ticketedAt) }),
            Triple("ticket-to-run", "Ticket → run started", runs.mapNotNull { between(it.ticketedAt, it.runStartedAt) }),
            Triple("run-agent", "Run: agent working", runs.mapNotNull { it.agentActiveMs }),
            Triple("run-human-wait", "Run: waiting for a human", runs.mapNotNull { it.humanWaitMs }),
            Triple("pr-to-first-review", "PR opened → first review", runs.mapNotNull { between(it.prOpenedAt, it.firstReviewAt) }),
            Triple("review-to-merge", "First review → merged", merged.mapNotNull { between(it.firstReviewAt, it.prClosedAt) }),
            Triple(END_TO_END, "Detection → merged (end to end)", merged.mapNotNull { between(it.detectedAt, it.prClosedAt) }),
        )
    }

    /**
     * Work in progress now, for the stages durable can count without guessing: tickets of FIX watches waiting for their run, and the PRs of the
     * runs of the last [WIP_DAYS] days still open, without a review / reviewed. The other stages are null (an alert-only item never gets a ticket,
     * a run's waits are only known once it ends): a missing figure, not a zero.
     */
    fun wip(): Map<String, Int> {
        val now = clock.instant()
        val open = records(now.minus(Duration.ofDays(WIP_DAYS)), now.plus(Duration.ofDays(1)))
            .filter { it.outcome == RunOutcome.PULL_REQUEST && it.pullRequestUrl != null && it.merged == null && it.prClosedAt == null }
        val waitingRun = watches.findAll().filter { it.actions.mode == WatchMode.FIX }.sumOf { w ->
            incidents.findByWatch(w.id, setOf(IncidentStatus.TICKETED)).count { it.workflowId == null }
        }
        return mapOf(
            "ticket-to-run" to waitingRun,
            "pr-to-first-review" to open.count { it.firstReviewAt == null },
            "review-to-merge" to open.count { it.firstReviewAt != null },
        )
    }

    /**
     * The bottleneck view (§ 7): the last four weeks up to [to], against the four weeks before. Three fixed rules, each needing at least
     * [MIN_RUNS] runs (a recurring failure: 2); a rule without enough runs is listed in [Bottlenecks.notEnoughData], one with enough runs but
     * nothing notable gives no finding.
     */
    fun bottlenecks(to: Instant = clock.instant()): Bottlenecks {
        val from = to.minus(WINDOW)
        val current = records(from, to)
        val previous = records(from.minus(WINDOW), from)
        val findings = mutableListOf<Finding>()
        val notEnough = mutableListOf<String>()

        val now = stageValues(current).filter { it.first != END_TO_END }
        val before = stageValues(previous).associate { it.first to it.third }
        val comparable = now.filter { (stage, _, values) -> values.size >= MIN_RUNS && (before[stage]?.size ?: 0) >= MIN_RUNS }
        if (comparable.isEmpty()) {
            notEnough += "Slower stage: no stage has $MIN_RUNS runs in both the last four weeks and the four before."
        } else {
            comparable.mapNotNull { (stage, label, values) ->
                val p90 = percentile(values, 90)!!
                val was = percentile(before.getValue(stage), 90)!!
                val growth = p90 - was
                if (growth >= MIN_GROWTH_MS && p90 * 100 >= was * (100 + MIN_GROWTH_PERCENT)) {
                    growth to Finding(
                        "SLOWER_STAGE",
                        "$label is getting slower",
                        "90th percentile ${duration(p90)} over the last four weeks, ${duration(was)} the four weeks before " +
                            "(${values.size} and ${before.getValue(stage).size} runs).",
                        values.size,
                        stage,
                    )
                } else {
                    null
                }
            }.maxByOrNull { it.first }?.let { findings += it.second }
        }

        val failed = current.filter { it.outcome == RunOutcome.FAILED }
        val recurring = failureGroups(failed).filter { it.runs >= 2 }
        if (failed.size < 2) {
            notEnough += "Costly failure: fewer than 2 failed runs over the last four weeks."
        } else {
            recurring.maxWithOrNull(compareBy<FailureGroup> { it.costUsd }.thenBy { it.runs })?.let { f ->
                findings += Finding(
                    "COSTLY_FAILURE",
                    "Recurring failure: \"${f.cause}\"",
                    "${f.runs} failed runs over the last four weeks" + (if (f.costUsd > 0) ", $${money(f.costUsd)} spent on them." else "."),
                    f.runs,
                )
            }
        }

        val measured = now.sumOf { it.third.sum() }
        val human = now.filter { it.first in HUMAN_STAGES && it.third.size >= MIN_RUNS }
        if (human.isEmpty() || measured <= 0) {
            notEnough += "Human wait: no stage waiting for people has $MIN_RUNS runs over the last four weeks."
        } else {
            val (stage, label, values) = human.maxBy { it.third.sum() }
            val share = values.sum() * 100 / measured
            findings += Finding(
                "HUMAN_WAIT",
                "Most of the waiting for people: $label",
                "$share % of the time measured across the stages over the last four weeks (median ${duration(median(values))}, ${values.size} runs).",
                values.size,
                stage,
            )
        }
        return Bottlenecks(from, to, findings.take(3), notEnough)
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
            if (week.funnel.isNotEmpty()) appendLine("Funnel: " + week.funnel.joinToString(" → ") { "${it.count} ${it.label.lowercase()}" })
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
            bottlenecks(to).findings.firstOrNull { it.kind != "COSTLY_FAILURE" }?.let { b -> appendLine("Bottleneck (4 weeks): ${b.title} · ${b.detail}") }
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

    /**
     * The weekly send, for the scheduler (AgentOS ScheduledPrompt on the LOOP agent, `send_activity_digest`): the digest of the last complete
     * week, at most once per week whatever the number of calls. Never throws for a missing channel: it answers `sent = false` with the reason,
     * so that a schedule set up before Slack is connected does nothing and says why.
     */
    fun sendWeeklyDigest(): DigestSend {
        val (from, _) = weekOf(clock.instant().minus(Duration.ofDays(7)))
        val week = from.atZone(ZoneOffset.UTC).let { "${it.get(IsoFields.WEEK_BASED_YEAR)}-W%02d".format(it.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)) }
        if (checkpoints.find(DIGEST_CHECKPOINT, week) != null) return DigestSend(week, false, true, "The digest of $week was already sent.")
        val channel = props.digestChannel.trim()
        if (channel.isEmpty()) return DigestSend(week, false, false, "No Slack channel for the digest (DURABLE_ACTIVITY_DIGEST_CHANNEL): nothing sent.")
        if (!notifier.send(channel, digest(from))) return DigestSend(week, false, false, "Slack refused the digest of $week: it will be tried again at the next call.")
        checkpoints.save(DIGEST_CHECKPOINT, week, "{\"sentAt\":\"${clock.instant()}\"}")
        return DigestSend(week, true, false, "Digest of $week sent to $channel.")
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
        /** The longest period one read may cover. */
        const val MAX_DAYS = 400L

        /**
         * The period of a read: [from] and [to] are ISO dates (`2026-12-14`, UTC, `to` excluded) or instants; default: the 28 days before [now].
         * Refused when [from] is not before [to] or the period is longer than [MAX_DAYS]. Pure.
         */
        fun range(from: String?, to: String?, now: Instant): Pair<Instant, Instant> {
            val end = to?.let { parseDate(it) } ?: now
            val start = from?.let { parseDate(it) } ?: end.minus(Duration.ofDays(28))
            require(start < end) { "from must be before to" }
            require(Duration.between(start, end) <= Duration.ofDays(MAX_DAYS)) { "At most $MAX_DAYS days at a time" }
            return start to end
        }

        fun parseDate(text: String): Instant =
            runCatching { java.time.LocalDate.parse(text.trim()).atStartOfDay(ZoneOffset.UTC).toInstant() }.getOrNull()
                ?: runCatching { Instant.parse(text.trim()) }.getOrNull()
                ?: throw IllegalArgumentException("Not a date: use 2026-12-14 or an ISO instant")

        private const val MAX_RECORDS = 5000
        private const val END_TO_END = "end-to-end"
        /**
         * Sources whose items are not deliveries and stay out of the funnel: other runs watched, and (until its triage exists) the feedback
         * channel, whose every message would otherwise count as a loss.
         */
        private val MONITORING = setOf(SourceKind.FACTORY_RUNS, SourceKind.GITHUB_ACTIONS, SourceKind.SLACK_CHANNEL)
        private const val WIP_DAYS = 90L
        private val WINDOW: Duration = Duration.ofDays(28)
        private const val MIN_RUNS = 5
        private const val MIN_GROWTH_PERCENT = 25
        private val MIN_GROWTH_MS = Duration.ofMinutes(10).toMillis()
        /** The stages where the chain waits for people: a ticket to be ready, an answer during the run, a review, a merge. */
        private val HUMAN_STAGES = setOf("ticket-to-run", "run-human-wait", "pr-to-first-review", "review-to-merge")
        private const val DIGEST_CHECKPOINT = "activity-digest"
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
