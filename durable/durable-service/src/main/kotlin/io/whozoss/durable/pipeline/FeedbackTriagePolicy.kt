package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.FeedbackDecision
import io.whozoss.durable.domain.FeedbackPrecedent
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.WatchRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The `FEEDBACK` profile (Slack feedback channel, docs/slack-feedback-design.md), **lot 2: triage, still nothing written**. The judge
 * says what a message is (bug / evolution / question / noise, command `feedback`), the rules of § 5 decide what durable would do
 * ([FeedbackDecision]) and the item keeps both ([FeedbackState], attribute `feedback`): shown in the cockpit, nothing posted in Slack,
 * no Jira ticket. Only noise the judge is sure of is muted, in durable. Never critical, so no alert either.
 *
 * A message is triaged once: read again (a retried sweep, an edited message) it keeps its triage. When the judge cannot answer
 * (disabled, over the sweep's call budget, broken answer) the item stays DETECTED without triage, and since the channel's cursor
 * has moved on, DEDUPE brings it back itself at the next sweeps (at most [RETRIES_PER_SWEEP], oldest first) until it is triaged.
 * Duplicates with existing tickets and the tickets themselves are lot 3.
 */
@Component
class FeedbackTriagePolicy(
    private val incidents: IncidentRepository,
    private val judge: Judge,
    /** With [memory]: the corrections kept in coday-memory, for the watches that name its integration; null in fixtures without memory. */
    private val watches: WatchRepository? = null,
    private val memory: FeedbackMemory? = null,
) : TriagePolicy {
    override val profile = TriageProfile.FEEDBACK

    override fun gate(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): List<Candidate> =
        candidates.map { it.copy(critical = false, criticality = null, category = IncidentCategory.UNKNOWN, gateReason = GATE_REASON) }

    override fun dedupe(candidates: List<Candidate>, watch: Watch, scope: JudgeScope): DedupeOutcome {
        val unique = candidates.distinctBy { it.fingerprint }
        val kept = unique.map { candidate ->
            val known = incidents.findByFingerprint(watch.id, candidate.fingerprint)
            if (known == null) candidate else candidate.copy(incidentId = known.id, isNew = false)
        }
        return DedupeOutcome(kept + untriaged(watch, kept.map { it.fingerprint }.toSet()), duplicates = candidates.size - unique.size)
    }

    override fun triage(candidate: Candidate, existing: WorkItem?, scope: JudgeScope, now: Instant): TriageOutcome {
        if (existing != null && FeedbackState.of(existing.attributes) != null) return TriageOutcome(IncidentCategory.UNKNOWN, emptyList())
        val judged = judge.feedback(candidate, scope, precedents(candidate, scope))
        val answer = judged.value ?: return TriageOutcome(IncidentCategory.UNKNOWN, listOfNotNull(judged.verdict))
        val decision = FeedbackDecision.of(answer.classification, answer.confidence)
        val state = FeedbackState(
            classification = answer.classification,
            confidence = answer.confidence,
            probability = answer.probability,
            decision = decision,
            at = now.toString(),
        )
        val muted = decision == FeedbackDecision.MUTE
        return TriageOutcome(
            category = if (muted) IncidentCategory.NOISE else IncidentCategory.UNKNOWN,
            verdicts = listOfNotNull(judged.verdict),
            status = if (muted) IncidentStatus.MUTED else null,
            note = if (muted) "feedback: ${answer.classification} (${answer.confidence}), muted" else null,
            attributes = state.toAttributes(emptyMap()),
        )
    }

    /**
     * The last messages of the watch a triager corrected (the judge was wrong), newest first: shown to the judge as precedents. Read once per
     * sweep and watch (the policy serves every watch, so only the last sweep of each is kept).
     */
    /**
     * The precedents of one message: what coday-memory holds for messages like it (when the watch names a memory integration, at most
     * [MEMORY_SEARCHES_PER_SWEEP] searches per sweep), then the last corrections of the watch; at most [PRECEDENTS], no text twice.
     */
    private fun precedents(candidate: Candidate, scope: JudgeScope): List<FeedbackPrecedent> {
        val own = corrections(scope)
        val watch = scope.watchId?.let { id -> watches?.findById(id) }
        val remembered = if (watch != null && memory != null && memory.enabled(watch) && searchAllowed(scope)) {
            memory.precedents(watch, candidate.evidence.firstOrNull()?.message ?: candidate.title).take(MEMORY_PRECEDENTS)
        } else {
            emptyList()
        }
        return (remembered + own).distinctBy { it.text.trim().lowercase() }.take(PRECEDENTS)
    }

    private fun searchAllowed(scope: JudgeScope): Boolean {
        val key = scope.watchId ?: return false
        val (sweep, used) = searches[key]?.takeIf { it.first == scope.sweepId } ?: (scope.sweepId to 0)
        if (used >= MEMORY_SEARCHES_PER_SWEEP) return false
        searches[key] = sweep to used + 1
        return true
    }

    private val searches = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, Int>>()

    private fun corrections(scope: JudgeScope): List<FeedbackPrecedent> {
        val watchId = scope.watchId ?: return emptyList()
        precedentCache[watchId]?.takeIf { it.first == scope.sweepId }?.let { return it.second }
        val found = incidents.findByWatch(watchId)
            .asSequence()
            .filter { it.sourceKind == SourceKind.SLACK_CHANNEL }
            .mapNotNull { item -> FeedbackState.of(item.attributes)?.takeIf { it.corrected }?.let { item to it } }
            .sortedByDescending { (_, st) -> st.correctedAt.orEmpty() }
            .take(PRECEDENTS)
            .map { (item, st) ->
                FeedbackPrecedent(item.samples.firstOrNull()?.message ?: item.title.orEmpty(), st.classification, st.judgeClassification)
            }
            .toList()
        precedentCache[watchId] = scope.sweepId to found
        return found
    }

    private val precedentCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String?, List<FeedbackPrecedent>>>()

    /** The items of the watch still waiting for their triage, as candidates of this sweep; none while the judge is off. */
    private fun untriaged(watch: Watch, inBatch: Set<String>): List<Candidate> {
        if (!judge.enabled) return emptyList()
        return incidents.findByWatch(watch.id, setOf(IncidentStatus.DETECTED))
            .asSequence()
            .filter { it.sourceKind == SourceKind.SLACK_CHANNEL && it.fingerprint !in inBatch && FeedbackState.of(it.attributes) == null }
            .sortedBy { it.firstSeen }
            .take(RETRIES_PER_SWEEP)
            .map { item ->
                Candidate(
                    fingerprint = item.fingerprint,
                    sourceId = item.sourceId.orEmpty(),
                    sourceKind = item.sourceKind,
                    title = item.title.orEmpty(),
                    count = item.occurrences,
                    firstSeen = item.firstSeen,
                    lastSeen = item.lastSeen,
                    evidence = item.samples,
                    attributes = item.attributes,
                    externalKey = item.externalKey,
                    incidentId = item.id,
                    isNew = false,
                    gateReason = RETRY_REASON,
                )
            }
            .toList()
    }

    companion object {
        /** Items brought back for a triage the judge could not give earlier, per sweep: the rest waits for the next ones. */
        const val RETRIES_PER_SWEEP = 20
        /** Corrections shown to the judge with each message. */
        const val PRECEDENTS = 8
        /** Memories among them, the most alike first. */
        const val MEMORY_PRECEDENTS = 3
        const val MEMORY_SEARCHES_PER_SWEEP = 20
        private const val GATE_REASON = "feedback: classified by the judge, decided by the rules, nothing written"
        private const val RETRY_REASON = "feedback: not triaged yet, asked again"
    }
}
