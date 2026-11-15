package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.ReadinessCriterion
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.judge.JudgeCommand
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The `TICKET` profile (Jira): a ticket is already a decision somebody took, so no criticality is judged: every
 * ticket of the source is critical and of category CODE. What is judged, when the watch asks for it
 * (`rules.readiness.enabled`, and a judge is configured), is whether the ticket is **complete enough to be fixed
 * without asking anybody** (command `readiness`):
 *
 * - READY: critical, CODE: planned as before (transitions, workflow);
 * - INCOMPLETE: the item is NEEDS_INFO (open, never a workflow, not critical); the planner asks for what it lacks
 *   (Jira comment + Slack), once per content hash;
 * - NOT_A_BUG: the item is MUTED (`not a bug: <reason>`), Slack is told once.
 *
 * Only a ticket the watch has no item for yet, and a NEEDS_INFO one whose **content** changed since its last verdict
 * (hash of summary + description, not Jira's `updated`: our own comment changes that one), is judged. Any other
 * known item keeps today's behaviour. A judge that cannot answer (call budget, error) decides nothing: a new ticket
 * waits for the next sweep (no item yet), a NEEDS_INFO one stays as it is.
 *
 * Before all that, a watch that starts with a baseline records the tickets of its first sweep as BASELINE: closed,
 * never judged, never planned, and still BASELINE whatever happens to the ticket, except for a ticket a human puts in a
 * `Ready` status (see below), which never waits behind a baseline and leaves it on the next sweep if it was recorded in it.
 *
 * `rules.statuses` is the filter of the ticket statuses the watch wants (case-insensitive, empty = every status; the
 * Datadog default list is never taken for one). A ticket in another status is not tracked (no item yet) or left as it
 * is (known item): never critical, never judged. A watch that names statuses has no backlog to hide, so it has no
 * baseline: the tickets in those statuses are treated at the first sweep. And for a Jira ticket (TICKET profile), being
 * in one of those statuses (or, with no filter, in a `Ready` one: `Ready`, `Ready for Dev`, `Ready for fix`, `Prêt`...) means a human already
 * triaged it: it is critical and CODE by the rules alone, the readiness judge is not asked.
 *
 * The item is created with the source ticket as its `jiraKey` (see the sweep), so no ticket is ever created for it.
 * A ticket that leaves the source stops being followed, unless a Factory workflow runs for it: that one is still
 * reconciled (and never cancelled).
 */
@Component
open class TicketTriagePolicy(
    private val incidents: IncidentRepository,
    private val judge: Judge,
) : TriagePolicy {
    override val profile: TriageProfile = TriageProfile.TICKET

    /** Where an item goes back to once its ticket was completed (or readiness is no longer asked): where a new one starts. */
    protected open val startStatus: IncidentStatus = IncidentStatus.TICKETED

    /** Why a candidate must be left alone because somebody already owns it (GitHub issues: an assignee), or null. Never for Jira. */
    protected open fun assignedReason(candidate: Candidate, watch: Watch): String? = null

    /** Whether a BASELINE item that nobody else owns leaves the baseline at the next sweep and is judged like a new one (never for Jira). */
    protected open fun leavesBaseline(watch: Watch): Boolean = false

    /** History note of an item that left the baseline. */
    protected open val leftBaselineNote: String = TRIAGED_NOTE

    override fun gate(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): List<Candidate> {
        val readiness = watch.rules.readiness
        val readinessActive = readiness.enabled && judge.enabled
        val statuses = statusFilter(watch)
        // The first sweep of the watch: it has never completed one (a sweep that found nothing still counts) and holds no item.
        // A watch that names the statuses it wants asked for exactly those tickets: nothing of them is a backlog to hide.
        val firstSweep = watch.rules.baselineEnabled && statuses.isEmpty() && watch.lastSweepAt == null &&
            incidents.findByWatch(watch.id).isEmpty()
        return candidates.mapNotNull { candidate ->
            val existing = incidents.findByFingerprint(watch.id, candidate.fingerprint)
            val assigned = assignedReason(candidate, watch)
            val result = when {
                // Somebody already owns it: never treated, never sent to Factory. Not tracked when new, left alone when known.
                assigned != null -> existing?.let { hold(candidate, assigned) }
                // Not a status the watch wants: not tracked when new, left alone when known.
                statuses.isNotEmpty() && statusOf(candidate)?.let { it in statuses } != true ->
                    existing?.let { hold(candidate, "status ${candidate.status ?: "unknown"} is not watched") }
                // A human already triaged it in the source: no baseline, no judge between it and the workflow. A NEEDS_INFO item is
                // released, a BASELINE one (recorded before it was Ready) and a MUTED one that had left the source and returned are healed:
                // triage() brings them back to where a ticket starts.
                triagedByHuman(candidate, statuses) &&
                    (existing == null || existing.status.open || existing.status == IncidentStatus.BASELINE || leftTheSource(existing)) ->
                    rulesOnly(candidate, "status ${candidate.status}: already triaged by a human")
                existing == null && firstSweep -> candidate.copy(
                    baseline = true, critical = false, category = IncidentCategory.CODE,
                    gateReason = "already in the source when the watch started (baseline)",
                )
                existing?.status == IncidentStatus.BASELINE && !leavesBaseline(watch) -> hold(candidate, "baseline")
                // The source could not read the whole text: no verdict is drawn from a part of it (READY least of all).
                readinessActive && candidate.attributes[Readiness.DETAIL_PARTIAL] == true ->
                    hold(candidate, "partial read: readiness not concluded")
                !readinessActive -> rulesOnly(candidate)
                existing == null -> judged(candidate, readiness.criteria, scope, existing = null)
                // A baseline item that may leave the baseline (and nobody owns): judged like a new one.
                existing.status == IncidentStatus.BASELINE -> judged(candidate, readiness.criteria, scope, existing = null)
                // An item kept without a verdict because of a partial read (now read entirely) or a judge failure: judged like a new one.
                (existing.attributes[Readiness.DETAIL_PARTIAL] == true || existing.attributes[Readiness.UNJUDGED] == true) &&
                    existing.status.open && existing.status != IncidentStatus.NEEDS_INFO ->
                    judged(candidate, readiness.criteria, scope, existing = null)
                // Reopened by hand (cockpit) or in progress: today's rules. A ticket that had left the source and returned is
                // re-evaluated too. Other closed items (resolved, muted by hand, failed...): left alone.
                existing.status != IncidentStatus.NEEDS_INFO ->
                    if (existing.status.open) rulesOnly(candidate)
                    else if (leftTheSource(existing)) if (readinessActive) judged(candidate, readiness.criteria, scope, existing) else rulesOnly(candidate)
                    else hold(candidate, "closed")
                // NEEDS_INFO: judged again only when somebody changed the ticket.
                Readiness.hashOf(existing) == hashOf(candidate) -> hold(candidate, "waiting for the ticket to change")
                else -> judged(candidate, readiness.criteria, scope, existing)
            }
            // Remembered on the item (a GitHub issue): the planner never starts a run for an item somebody took in the meantime.
            if (profile == TriageProfile.ISSUE) result?.let { it.copy(attributes = it.attributes + (Readiness.ASSIGNMENT_HOLD to (assigned != null))) } else result
        }
    }

    /** Today's rule, and the one of a watch without readiness: every ticket of the source is critical and CODE. */
    private fun rulesOnly(candidate: Candidate, why: String = "every ticket of the source is critical") = candidate.copy(
        critical = true,
        criticality = null,
        category = IncidentCategory.CODE,
        gateReason = why,
    )

    /**
     * The statuses the watch keeps, lowercased (plus French/English equivalents for Ready / In Progress / To Do / Done);
     * empty = every status. The Datadog default of `rules.statuses` is not a filter of tickets: it is ignored.
     */
    private fun statusFilter(watch: Watch): Set<String> {
        val raw = watch.rules.statuses.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
            .takeUnless { it == LOG_DEFAULT_STATUSES }.orEmpty()
        if (raw.isEmpty()) return emptySet()
        return buildSet {
            addAll(raw)
            if (raw.any { isReadyStatus(it) }) addAll(READY_STATUSES)
            if (raw.any { it in IN_PROGRESS_STATUSES }) addAll(IN_PROGRESS_STATUSES)
            if (raw.any { it in TODO_STATUSES }) addAll(TODO_STATUSES)
            if (raw.any { it in DONE_STATUSES }) addAll(DONE_STATUSES)
        }
    }

    private fun statusOf(candidate: Candidate): String? = candidate.status?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /** A Jira ticket whose status says a human decided it is ready: one of the watch's statuses, else a `Ready` one. */
    private fun triagedByHuman(candidate: Candidate, statuses: Set<String>): Boolean {
        if (profile != TriageProfile.TICKET) return false
        val status = statusOf(candidate) ?: return false
        return if (statuses.isNotEmpty()) status in statuses || (statuses.any { isReadyStatus(it) } && isReadyStatus(status)) else isReadyStatus(status)
    }

    /** `Ready`, `Ready for Dev`, `Ready to dev`, `Prêt`... but not what comes after the development (`Ready for review`, `Ready for QA`...). */
    private fun isReadyStatus(status: String): Boolean =
        status in READY_STATUSES ||
            ((status.startsWith("ready ") || status.startsWith("prêt ") || status.startsWith("pret ")) &&
                AFTER_DEVELOPMENT.none { it in status })

    /** Known ticket nothing is to be done about in this sweep: not critical, no verdict, no status change. */
    private fun hold(candidate: Candidate, why: String) = candidate.copy(
        critical = false, criticality = null, category = IncidentCategory.CODE, gateReason = why,
    )

    private fun judged(
        candidate: Candidate,
        criteria: List<ReadinessCriterion>,
        scope: JudgeScope,
        existing: WorkItem?,
    ): Candidate {
        val raw = judge.readiness(candidate, criteria, scope).value
            // No answer (judge unavailable, call budget reached, or API error): still record the item in the watch so it
            // is visible in the cockpit (not critical, no action yet), and judge it again on the next sweep.
            ?: return hold(candidate, UNJUDGED_REASON).copy(attributes = candidate.attributes + (Readiness.UNJUDGED to true))
        val answer = Readiness.normalize(raw, criteria)
        val cleaned = candidate.copy(attributes = candidate.attributes - Readiness.UNJUDGED)
        return when (answer.verdict) {
            ReadinessVerdict.READY -> cleaned.copy(
                critical = true, criticality = null, category = IncidentCategory.CODE, readiness = answer,
                gateReason = "ready for a fix",
            )
            ReadinessVerdict.INCOMPLETE -> cleaned.copy(
                critical = false, criticality = null, category = IncidentCategory.CODE, readiness = answer,
                gateReason = "incomplete: missing ${answer.missing.joinToString()}",
            )
            ReadinessVerdict.NOT_A_BUG -> cleaned.copy(
                critical = false, criticality = null, category = IncidentCategory.CODE, readiness = answer,
                gateReason = "not a bug",
            )
        }
    }

    override fun dedupe(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): DedupeOutcome =
        DedupeOutcome(
            candidates.map { candidate ->
                val exact = incidents.findByFingerprint(watch.id, candidate.fingerprint)
                if (exact == null) {
                    candidate
                } else {
                    // Never "reopened": a ticket resolved or muted by hand stays so while it is in the filter.
                    candidate.copy(incidentId = exact.id, isNew = false)
                }
            },
            duplicates = 0,
        )

    override fun triage(candidate: Candidate, existing: WorkItem?, scope: JudgeScope, now: Instant): TriageOutcome {
        if (candidate.baseline) {
            // Every ticket of the source is CODE (never "untriaged"): the baseline is a status of the watch, not a category.
            return TriageOutcome(IncidentCategory.CODE, emptyList(), IncidentStatus.BASELINE, "baseline: already in the source when the watch started")
        }
        // A baseline ticket (or one muted when it left the source) stays as it is unless it is back and critical:
        // it then returns to where a ticket of the source starts and the planner takes it from there. A baseline item judged
        // in this sweep (it left the baseline) follows its verdict below.
        val leftBaseline = existing?.status == IncidentStatus.BASELINE && candidate.readiness != null
        if (!leftBaseline && (existing?.status == IncidentStatus.BASELINE || (existing != null && leftTheSource(existing)))) {
            return if (candidate.critical) {
                TriageOutcome(IncidentCategory.CODE, emptyList(), startStatus, if (existing?.status == IncidentStatus.BASELINE) leftBaselineNote else TRIAGED_NOTE)
            } else {
                TriageOutcome(IncidentCategory.CODE, emptyList())
            }
        }
        val answer = candidate.readiness
            ?: return if (existing == null && candidate.attributes[Readiness.UNJUDGED] == true) {
                TriageOutcome(IncidentCategory.CODE, emptyList(), startStatus, UNJUDGED_REASON)
            } else if (existing?.status == IncidentStatus.NEEDS_INFO && candidate.critical) {
                // Readiness was switched off (or there is no judge any more) while the ticket waited for information:
                // it goes back to where the ticket of a source starts, planned by today's rules.
                TriageOutcome(IncidentCategory.CODE, emptyList(), startStatus, "readiness no longer asked")
            } else {
                TriageOutcome(IncidentCategory.CODE, emptyList())
            }
        val reason = answer.reason?.takeIf { it.isNotBlank() }
        val attributes = mapOf(
            Readiness.READINESS_HASH to hashOf(candidate),
            Readiness.VERDICT to answer.verdict.name,
            Readiness.MISSING to answer.missing,
            Readiness.REASON to reason,
        )
        val verdict = JudgeVerdict(
            command = JudgeCommand.READINESS.id,
            version = JudgeCommand.READINESS.version,
            value = answer.verdict.name,
            reason = listOfNotNull(
                answer.missing.takeIf { it.isNotEmpty() }?.let { "missing: ${it.joinToString()}" },
                reason,
            ).joinToString(" — ").ifBlank { null },
            at = now,
        )
        return when (answer.verdict) {
            // From NEEDS_INFO the item goes back to where a ticket of the source starts: the planner takes it from there.
            ReadinessVerdict.READY -> TriageOutcome(
                IncidentCategory.CODE, listOf(verdict),
                status = if (existing == null) null else startStatus,
                note = existing?.let { if (it.status == IncidentStatus.BASELINE) leftBaselineNote else COMPLETED_NOTE }, attributes = attributes,
            )
            ReadinessVerdict.INCOMPLETE -> TriageOutcome(
                IncidentCategory.CODE, listOf(verdict), IncidentStatus.NEEDS_INFO,
                "incomplete: missing ${answer.missing.joinToString()}", attributes,
            )
            ReadinessVerdict.NOT_A_BUG -> TriageOutcome(
                IncidentCategory.CODE, listOf(verdict), IncidentStatus.MUTED, "not a bug: ${reason ?: "no reason given"}", attributes,
            )
        }
    }

    override fun release(sweepId: String) = judge.forget(sweepId)

    /** The content hash of what the source read (set by the adapter), else computed from the ticket text. */
    private fun hashOf(candidate: Candidate): String =
        candidate.attributes[Readiness.CONTENT_HASH] as? String
            ?: candidate.ticketText().let { Readiness.contentHash(it.summary, it.description) }

    override fun gone(item: WorkItem, watch: Watch, now: Instant): WorkItem? = when {
        // The PR is open and its ticket move done (or not configured): nothing left to supervise. While the move is
        // pending the item stays open so that the next PLAN still does it (the filter may exclude the new status).
        item.status == IncidentStatus.IN_REVIEW && !pending(watch.actions.ticketTransitions.onPullRequest, item) ->
            item.withStatus(IncidentStatus.RESOLVED, now, LEFT_THE_SOURCE)
        // Not started yet and never moved by us: nobody works on it, stop following it.
        item.status in NOT_STARTED && item.workflowId == null && item.appliedTransitions.isEmpty() ->
            item.withStatus(IncidentStatus.MUTED, now, LEFT_THE_SOURCE)
        // A workflow runs for it (FIXING, BLOCKED): still reconciled, never cancelled. Moved by us (a transition
        // applied) but its workflow not started yet: it still has to start.
        else -> null
    }

    private fun leftTheSource(item: WorkItem): Boolean =
        item.status == IncidentStatus.MUTED && item.history.lastOrNull()?.note == LEFT_THE_SOURCE

    private fun pending(target: String?, item: WorkItem): Boolean =
        target?.isNotBlank() == true && ActionPlanner.transitionKey(target) !in item.appliedTransitions

    companion object {
        const val LEFT_THE_SOURCE = "left the source"

        /** History note of a ticket that went from NEEDS_INFO to ready: the sweep counts and announces it like a new one. */
        const val COMPLETED_NOTE = "ready: the ticket was completed"

        /** History note of a ticket recorded as BASELINE that a human has since put in a Ready status: announced like a new one too. */
        const val TRIAGED_NOTE = "ready: triaged by a human"

        /** History note of a GitHub issue recorded as BASELINE that left the baseline: announced like a new one. */
        const val LEFT_BASELINE_NOTE = "ready: left the baseline"
        const val UNJUDGED_REASON = "readiness not judged (judge unavailable)"
        private val READY_STATUSES = setOf(
            "ready", "ready for dev", "ready for development", "ready for fix", "ready to dev",
            "prêt", "pret", "selected for development", "ready for sprint",
        )
        private val IN_PROGRESS_STATUSES = setOf("in progress", "en cours")
        private val TODO_STATUSES = setOf("to do", "todo", "à faire", "a faire", "open", "ouvert", "new", "nouveau")
        private val DONE_STATUSES = setOf("done", "terminé", "termine", "closed", "fermé", "ferme", "resolved", "résolu", "resolu")
        private val AFTER_DEVELOPMENT = listOf("review", "qa", "test", "release", "deploy", "prod", "merge", "done")
        private val LOG_DEFAULT_STATUSES = WatchRules().statuses.map { it.lowercase() }.toSet()
        private val NOT_STARTED = setOf(IncidentStatus.DETECTED, IncidentStatus.TICKETED, IncidentStatus.NEEDS_INFO)
    }
}
