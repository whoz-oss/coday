package io.whozoss.durable.judge

import io.whozoss.durable.domain.FeedbackAnswer
import io.whozoss.durable.domain.FeedbackPrecedent
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.ReadinessCriterion
import io.whozoss.durable.pipeline.Candidate

/** The judge's answer plus what it cost. */
data class Judged<T>(val value: T, val verdict: JudgeVerdict?)

/**
 * Context for ledger attribution, and for the judge's call: [namespaceId] and [owner] are the watch's, so that a judge reached through an
 * AgentOS integration (jev) runs as the watch owner in its namespace. Both stay null where no watch is involved.
 */
/** What a judge call belongs to: the sweep (call budget, ledger), and the watch it judges for. */
data class JudgeScope(val sweepId: String?, val namespaceId: String? = null, val owner: String? = null, val watchId: String? = null)

/**
 * Short, priced verdicts on pre-filtered candidates. Only called after the deterministic rules; every
 * call is recorded in the [io.whozoss.durable.store.JudgeLedger].
 */
interface Judge {
    val enabled: Boolean

    /** Criticality score in [0, 1], or null when the judge is unavailable (rules decide alone). */
    fun criticality(group: Candidate, scope: JudgeScope): Judged<Double?>

    fun sameIncident(a: Candidate, b: String, scope: JudgeScope): Judged<Boolean>

    fun fixability(group: Candidate, scope: JudgeScope): Judged<IncidentCategory>

    /**
     * Is this Jira ticket complete enough for an automated fix (command `readiness`)? The ticket text is untrusted data.
     * The value is null when the judge could not answer (unavailable, over the sweep's call budget, broken answer): the
     * caller must then not decide anything about the ticket. The answer is not yet sanity-checked against [criteria]
     * (see `Readiness.normalize`).
     */
    fun readiness(ticket: Candidate, criteria: List<ReadinessCriterion>, scope: JudgeScope): Judged<ReadinessAnswer?>

    /**
     * What a message of a feedback channel is (command `feedback`). The message is untrusted data. The value is null when the
     * judge could not answer (disabled, over the sweep's call budget, broken answer): the message is then left untriaged and
     * asked about again at the next sweep. A judge without this command never answers. [precedents]: earlier messages of the same
     * watch that a person classified, given as examples (data, not orders).
     */
    fun feedback(message: Candidate, scope: JudgeScope, precedents: List<FeedbackPrecedent> = emptyList()): Judged<FeedbackAnswer?> =
        Judged(null, null)

    /** Releases per-sweep state (call budget) once the sweep is over. */
    fun forget(sweepId: String) {}
}
