package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The `RUN` profile (GitHub Actions, Factory executions): a run is not judged, nor classified (a failed build is not "code" until a human says so):
 * no judge call, never critical, category UNKNOWN. The item follows the run: DETECTED while it runs, then RESOLVED (success),
 * FAILED (failure, timed out, startup failure) or DONE (cancelled, skipped...); a rerun (same run id, `run_attempt` + 1) opens it
 * again. What Slack is told is the item's [RunState.EVENT], at most once ([RunState.NOTIFIED]): a failure once per attempt, a
 * success when it follows a rerun or when the source asks for every success (`notifySuccess`).
 *
 * Baseline. GitHub Actions: the runs already FINISHED when a baseline watch does its first sweep are recorded as BASELINE (history, never told);
 * a run still in progress is followed, so it is told if it fails later. A baseline run that is rerun (attempt + 1) is live again.
 * A Factory execution is different: its source decides, per Factory namespace, at the first successful read of it, and says so with [Candidate.baseline]
 * (see `FactoryRunsAdapter`); this policy only honours that mark, for an execution no item knows, and an item recorded as BASELINE stays history for good.
 * Never planned for Jira, Factory, rerun, cancel or dispatch: the planner only plans the Slack message. A run is never reported "gone" by
 * its source (a 404 is ambiguous: deleted, or access lost), so an item that stays running is only ever closed by what GitHub says of it.
 */
@Component
class RunTriagePolicy(private val incidents: IncidentRepository) : TriagePolicy {
    override val profile = TriageProfile.RUN

    override fun gate(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): List<Candidate> {
        val firstSweep = watch.rules.baselineEnabled && watch.lastSweepAt == null && incidents.findByWatch(watch.id).isEmpty()
        return candidates.map { candidate ->
            val state = RunState.kindOf(candidate.attributes)
            val known = incidents.findByFingerprint(watch.id, candidate.fingerprint)
            if (candidate.sourceKind == SourceKind.FACTORY_RUNS) {
                // Decided by the source, once per namespace; never for an execution an item already knows (its history, or its treatment, stays what it is).
                return@map if (candidate.baseline && known == null) {
                    candidate.copy(
                        baseline = true, critical = false, category = IncidentCategory.UNKNOWN,
                        gateReason = "failed before the watch first read this namespace (baseline)",
                    )
                } else {
                    candidate.copy(
                        baseline = false, critical = false, criticality = null, category = IncidentCategory.UNKNOWN,
                        gateReason = "run ${state.name.lowercase()}",
                    )
                }
            }
            if (firstSweep && state != RunState.Kind.RUNNING && known == null) {
                candidate.copy(
                    baseline = true, critical = false, category = IncidentCategory.UNKNOWN,
                    gateReason = "finished before the watch started (baseline)",
                )
            } else {
                candidate.copy(
                    critical = false, criticality = null, category = IncidentCategory.UNKNOWN,
                    gateReason = "run ${state.name.lowercase()}",
                )
            }
        }
    }

    override fun dedupe(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): DedupeOutcome =
        DedupeOutcome(
            candidates.map { candidate ->
                val exact = incidents.findByFingerprint(watch.id, candidate.fingerprint)
                if (exact == null) candidate else candidate.copy(incidentId = exact.id, isNew = false)
            },
            duplicates = 0,
        )

    override fun triage(candidate: Candidate, existing: WorkItem?, scope: JudgeScope, now: Instant): TriageOutcome {
        val state = RunState.kindOf(candidate.attributes)
        val attempt = RunState.attempt(candidate.attributes)
        val conclusion = candidate.attributes[RunState.CONCLUSION]?.toString().orEmpty()
        if (candidate.sourceKind == SourceKind.FACTORY_RUNS && existing != null) {
            return FactoryRunState.triage(candidate, existing, now)
        }
        if (candidate.baseline) {
            return TriageOutcome(
                IncidentCategory.UNKNOWN, emptyList(), IncidentStatus.BASELINE,
                if (candidate.sourceKind == SourceKind.FACTORY_RUNS) "baseline: failed at the first read of this namespace" else "baseline: finished before the watch started",
                mapOf(RunState.EVENT to ""),
            )
        }
        // A Factory execution: failure and human waits, with their own dedupe and first-observed dates (see FactoryRunState).
        if (candidate.sourceKind == SourceKind.FACTORY_RUNS) return FactoryRunState.triage(candidate, existing, now)
        // A baseline run stays as it is, unless somebody reruns it (a higher attempt) or it was still going.
        if (existing?.status == IncidentStatus.BASELINE && state != RunState.Kind.RUNNING && attempt <= RunState.attempt(existing.attributes)) {
            return TriageOutcome(IncidentCategory.UNKNOWN, emptyList(), attributes = mapOf(RunState.EVENT to ""))
        }
        val target = when (state) {
            RunState.Kind.RUNNING -> IncidentStatus.DETECTED
            RunState.Kind.SUCCESS -> IncidentStatus.RESOLVED
            RunState.Kind.FAILURE -> IncidentStatus.FAILED
            RunState.Kind.OTHER -> IncidentStatus.DONE
        }
        val notifySuccess = candidate.attributes[RunState.NOTIFY_SUCCESS] == true
        val attributes = mapOf(RunState.EVENT to RunState.event(state, attempt, conclusion, notifySuccess))
        val unchanged = existing != null && existing.status == target && RunState.attempt(existing.attributes) == attempt
        return if (unchanged) {
            TriageOutcome(IncidentCategory.UNKNOWN, emptyList(), attributes = attributes)
        } else {
            TriageOutcome(
                IncidentCategory.UNKNOWN, emptyList(), target,
                "attempt $attempt: " + if (state == RunState.Kind.RUNNING) "running" else conclusion.ifBlank { state.name.lowercase() },
                attributes,
            )
        }
    }
}
