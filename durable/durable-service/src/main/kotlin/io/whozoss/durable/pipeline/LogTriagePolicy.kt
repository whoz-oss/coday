package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The `LOG` profile (Datadog, later Kibana): the behaviour the pipeline always had. GATE = deterministic
 * rules then the judge's criticality (reused for a known incident); DEDUPE = exact fingerprint then the
 * judge for near-duplicates of the same service and error type; TRIAGE = the judge's fixability, only
 * for critical groups.
 */
@Component
class LogTriagePolicy(
    private val incidents: IncidentRepository,
    private val judge: Judge,
) : TriagePolicy {
    override val profile = TriageProfile.LOG

    override fun gate(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): List<Candidate> =
        RuleGate.apply(candidates, watch.rules).kept.map { group ->
            // Known incident already judged: reuse its score instead of paying for a new verdict.
            val known = incidents.findByFingerprint(watch.id, group.fingerprint)
            if (known?.criticality != null) {
                group.copy(criticality = known.criticality, critical = known.criticality >= watch.rules.criticalScore)
            } else {
                val verdict = judge.criticality(group, scope)
                val score = verdict.value
                val critical = score?.let { it >= watch.rules.criticalScore } ?: rulesOnlyCritical(group, watch)
                group.copy(
                    criticality = score,
                    criticalityReason = verdict.verdict?.reason ?: if (score == null) "rules only (judge unavailable)" else null,
                    critical = critical,
                )
            }
        }

    override fun dedupe(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): DedupeOutcome {
        val open = incidents.findByWatch(watch.id, IncidentStatus.entries.filter { it.open }.toSet())
        var duplicates = 0
        val deduped = candidates.map { group ->
            val exact = incidents.findByFingerprint(watch.id, group.fingerprint)
            if (exact != null) {
                return@map group.copy(
                    incidentId = exact.id,
                    isNew = false,
                    reopened = exact.status == IncidentStatus.RESOLVED,
                )
            }
            // Near-duplicates: same service and error type, different fingerprint. Judge a few only.
            val similar = open.filter {
                it.service == group.service && it.errorType == group.errorType && it.fingerprint != group.fingerprint
            }.take(MAX_SAME_INCIDENT_CANDIDATES)
            val match = similar.firstOrNull { item ->
                // The known incident's normalised pattern only: raw log samples are never sent to the judge.
                judge.sameIncident(group, item.pattern, scope).value
            }
            if (match != null) {
                duplicates++
                group.copy(incidentId = match.id, isNew = false)
            } else {
                group
            }
        }
        return DedupeOutcome(deduped, duplicates)
    }

    override fun triage(candidate: Candidate, existing: WorkItem?, scope: JudgeScope, now: Instant): TriageOutcome {
        val verdicts = mutableListOf<JudgeVerdict>()
        if (candidate.criticality != null && existing?.criticality == null) {
            verdicts += JudgeVerdict(
                command = "criticality", version = "1", value = "%.2f".format(candidate.criticality),
                score = candidate.criticality, reason = candidate.criticalityReason, at = now,
            )
        }
        val category = when {
            existing != null && existing.category != IncidentCategory.UNKNOWN -> existing.category
            // Fixability is only worth a judge call for critical groups.
            candidate.critical -> judge.fixability(candidate, scope).also { judged -> judged.verdict?.let(verdicts::add) }.value
            else -> IncidentCategory.UNKNOWN
        }
        return TriageOutcome(category, verdicts)
    }

    override fun release(sweepId: String) = judge.forget(sweepId)

    private fun rulesOnlyCritical(group: Candidate, watch: Watch): Boolean =
        group.service?.lowercase() in watch.rules.criticalServices.map { it.lowercase() } ||
            group.count >= watch.rules.minOccurrences * RULES_ONLY_VOLUME_FACTOR

    private companion object {
        const val MAX_SAME_INCIDENT_CANDIDATES = 3
        const val RULES_ONLY_VOLUME_FACTOR = 10
    }
}
