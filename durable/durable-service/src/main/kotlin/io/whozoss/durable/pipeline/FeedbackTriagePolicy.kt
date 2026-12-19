package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The `FEEDBACK` profile (Slack feedback channel, docs/slack-feedback-design.md), **lot 1**: no triage yet. No judge call, never critical,
 * category UNKNOWN: each root message becomes an item DETECTED, shown in the cockpit, and nothing else happens to it. The classification
 * (bug / evolution / question / noise), the duplicates and the tickets are lot 2 and 3. A message read again (a retried sweep, an edited
 * message) is the same item: deduplicated by its fingerprint.
 */
@Component
class FeedbackTriagePolicy(private val incidents: IncidentRepository) : TriagePolicy {
    override val profile = TriageProfile.FEEDBACK

    override fun gate(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): List<Candidate> =
        candidates.map {
            it.copy(critical = false, criticality = null, category = IncidentCategory.UNKNOWN, gateReason = "feedback: read only, not triaged yet")
        }

    override fun dedupe(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): DedupeOutcome {
        val unique = candidates.distinctBy { it.fingerprint }
        val kept = unique.map { candidate ->
            val known = incidents.findByFingerprint(watch.id, candidate.fingerprint)
            if (known == null) candidate else candidate.copy(incidentId = known.id, isNew = false)
        }
        return DedupeOutcome(kept, duplicates = candidates.size - unique.size)
    }

    override fun triage(candidate: Candidate, existing: WorkItem?, scope: JudgeScope, now: Instant): TriageOutcome =
        TriageOutcome(IncidentCategory.UNKNOWN, emptyList())
}
