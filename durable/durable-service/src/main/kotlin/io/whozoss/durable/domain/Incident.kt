package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

/** Lifecycle of an incident. */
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
    ;

    val open: Boolean get() = this in setOf(DETECTED, TICKETED, FIXING, IN_REVIEW)
}

/** Triage category (fixability). */
enum class IncidentCategory { CODE, INFRA, THIRD_PARTY, NOISE, UNKNOWN }

@JsonIgnoreProperties(ignoreUnknown = true)
data class LogSample(
    val timestamp: Instant,
    val service: String?,
    val status: String?,
    /** Already scrubbed (emails, tokens, IPs, long digit runs masked). */
    val message: String,
    val host: String? = null,
    val logId: String? = null,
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
 * A group of log events sharing one fingerprint (service + error type + normalized message +
 * top stack frames), tracked across sweeps.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Incident(
    val id: String,
    val watchId: String,
    val fingerprint: String,
    val service: String?,
    val errorType: String?,
    /** Normalized message pattern (ids, numbers, uuids replaced by placeholders). */
    val pattern: String,
    val sourceId: String?,
    val category: IncidentCategory = IncidentCategory.UNKNOWN,
    val criticality: Double? = null,
    val critical: Boolean = false,
    val impact: Double = 0.0,
    val status: IncidentStatus = IncidentStatus.DETECTED,
    val occurrences: Long = 0,
    val lastWindowOccurrences: Long = 0,
    val firstSeen: Instant,
    val lastSeen: Instant,
    val samples: List<LogSample> = emptyList(),
    val verdicts: List<JudgeVerdict> = emptyList(),
    val history: List<StatusChange> = emptyList(),
    val jiraKey: String? = null,
    val workflowId: String? = null,
    val pullRequestUrl: String? = null,
    val pullRequestNumber: Int? = null,
    /** Times the incident came back after RESOLVED. */
    val reopenCount: Int = 0,
    /** Deep link to the Datadog Log Explorer for this group. */
    val datadogUrl: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    fun withStatus(next: IncidentStatus, at: Instant, note: String? = null): Incident =
        if (next == status && note == null) this
        else copy(status = next, history = history + StatusChange(next, at, note), updatedAt = at)
}
