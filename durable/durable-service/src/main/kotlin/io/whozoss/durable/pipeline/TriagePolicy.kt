package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.judge.JudgeScope
import org.springframework.stereotype.Component
import java.time.Instant

data class DedupeOutcome(val candidates: List<Candidate>, val duplicates: Int)

/**
 * What TRIAGE decided for a candidate: its [category] and the [verdicts] to record on its item, and, when the policy has
 * a say on the item's life (readiness, baseline), the [status] the item takes (null = as the engine decides) with its
 * history [note], and the [attributes] to merge into the item.
 */
data class TriageOutcome(
    val category: IncidentCategory,
    val verdicts: List<JudgeVerdict>,
    val status: IncidentStatus? = null,
    val note: String? = null,
    val attributes: Map<String, Any?> = emptyMap(),
)

/**
 * What the GATE, DEDUPE and TRIAGE phases do for one profile of source (logs, tickets, test cases,
 * runs). The engine stores the results as checkpoints and applies them; the policy decides.
 */
interface TriagePolicy {
    val profile: TriageProfile

    /** Keeps the candidates worth tracking, with their criticality. */
    fun gate(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): List<Candidate>

    /** Links candidates to the items they already belong to. */
    fun dedupe(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): DedupeOutcome

    /** Category of a candidate, and the verdicts to record on its item. */
    fun triage(candidate: Candidate, existing: WorkItem?, scope: JudgeScope, now: Instant): TriageOutcome

    /** Releases per-sweep state (judge call budget) once the sweep is over. */
    fun release(sweepId: String) {}

    /**
     * An open item whose source no longer lists it (ticket reassigned or closed): the item to save to stop
     * following it, or null to keep following it as it is.
     */
    fun gone(item: WorkItem, watch: Watch, now: Instant): WorkItem? = null
}

/** The policies by profile. */
@Component
class TriagePolicies(policies: List<TriagePolicy>) {
    private val byProfile = policies.associateBy { it.profile }
    private val all = policies

    /** The policy of the watch's enabled sources (one profile per watch). */
    fun forWatch(watch: Watch): TriagePolicy {
        val profiles = watch.sources.filter { it.enabled }.map { it.kind.profile }.distinct().ifEmpty { listOf(TriageProfile.LOG) }
        check(profiles.size == 1) { "Watch ${watch.name} mixes triage profiles $profiles: one profile per watch" }
        return byProfile[profiles.single()] ?: throw IllegalStateException("No triage policy for profile ${profiles.single()}")
    }

    fun release(sweepId: String) = all.forEach { it.release(sweepId) }
}
