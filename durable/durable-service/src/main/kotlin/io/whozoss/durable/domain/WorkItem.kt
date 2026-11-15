package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

/** Lifecycle of a tracked item. */
enum class IncidentStatus {
    DETECTED,
    TICKETED,
    FIXING,
    IN_REVIEW,
    RESOLVED,
    MUTED,

    /** Not code: infra / third party, alert only. */
    NOT_CODE,
    FAILED,

    /** Waiting for a human, or blocked in Factory and reported (not used yet). */
    BLOCKED,

    /** Finished without a PR (not used yet). */
    DONE,

    /**
     * A ticket the readiness judge found incomplete: open, never gets a workflow. It is asked for what it lacks (Jira
     * comment + Slack) and judged again when its content changes.
     */
    NEEDS_INFO,

    /**
     * A ticket that was already in the source when a `baseline` watch started: closed, never planned, never judged.
     * It stays so, wherever the ticket goes afterwards.
     */
    BASELINE,
    ;

    val open: Boolean get() = this in setOf(DETECTED, TICKETED, FIXING, IN_REVIEW, BLOCKED, NEEDS_INFO)
}

/** What the readiness judge says of a ticket: ready for an automated fix, lacking information, or not a bug at all. */
enum class ReadinessVerdict { READY, INCOMPLETE, NOT_A_BUG }

/**
 * The readiness judge's answer: the verdict, the ids of the criteria the ticket does not provide (required or not),
 * and a short reason. Sanity-checked by the code before it is used (see `Readiness.normalize`).
 */
data class ReadinessAnswer(val verdict: ReadinessVerdict, val missing: List<String>, val reason: String?)

/** Triage category (fixability). */
enum class IncidentCategory { CODE, INFRA, THIRD_PARTY, NOISE, UNKNOWN }

/** One piece of evidence of an item: for logs, a scrubbed log line. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class EvidenceSample(
    val timestamp: Instant,
    val service: String?,
    val status: String?,
    /** Already scrubbed (emails, tokens, IPs, long digit runs masked). */
    val message: String,
    val host: String? = null,
    val logId: String? = null,
    val attributes: Map<String, Any?> = emptyMap(),
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class JudgeVerdict(
    val command: String,
    val version: String,
    val value: String,
    val score: Double? = null,
    val reason: String? = null,
    val at: Instant,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class StatusChange(val status: IncidentStatus, val at: Instant, val note: String? = null)

/**
 * What a watch tracks across sweeps. For the log profile: a group of log events sharing one
 * fingerprint (service + error type + normalized message + top stack frames). Still stored under the
 * Neo4j label `DurableIncident`, and read from documents written before the generalisation (every new
 * field has a default).
 *
 * The log-shaped fields ([service], [errorType], [pattern], [samples], [datadogUrl]) stay typed here because
 * the cockpit reads them; the generic view of the same data is [attributes].
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class WorkItem(
    val id: String,
    val watchId: String,
    val fingerprint: String,
    val sourceKind: SourceKind = SourceKind.DATADOG_LOGS,
    val sourceId: String? = null,
    val title: String? = null,
    /** Key of the thing in its own system (source Jira ticket, TestRail case, supervised workflow). */
    val externalKey: String? = null,
    val service: String? = null,
    val errorType: String? = null,
    /** Normalized message pattern (ids, numbers, uuids replaced by placeholders). */
    val pattern: String = "",
    val attributes: Map<String, Any?> = emptyMap(),
    val category: IncidentCategory = IncidentCategory.UNKNOWN,
    val criticality: Double? = null,
    val critical: Boolean = false,
    val impact: Double = 0.0,
    val status: IncidentStatus = IncidentStatus.DETECTED,
    val occurrences: Long = 0,
    val lastWindowOccurrences: Long = 0,
    val firstSeen: Instant,
    val lastSeen: Instant,
    val samples: List<EvidenceSample> = emptyList(),
    val verdicts: List<JudgeVerdict> = emptyList(),
    val history: List<StatusChange> = emptyList(),
    val jiraKey: String? = null,
    val workflowId: String? = null,
    val pullRequestUrl: String? = null,
    val pullRequestNumber: Int? = null,
    /** Times the item came back after RESOLVED. */
    val reopenCount: Int = 0,
    /** Jira transitions (as configured: transition or status names) already applied to [jiraKey]: never planned twice. */
    val appliedTransitions: List<String> = emptyList(),
    /** Deep link to the Datadog Log Explorer for this group. */
    val datadogUrl: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun withStatus(next: IncidentStatus, at: Instant, note: String? = null): WorkItem =
        if (next == status && note == null) this
        else copy(status = next, history = history + StatusChange(next, at, note), updatedAt = at)
}
