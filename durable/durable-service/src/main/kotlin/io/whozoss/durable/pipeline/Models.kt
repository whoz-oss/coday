package io.whozoss.durable.pipeline

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.durable.domain.EvidenceSample
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.SourceKind
import java.time.Instant

/**
 * What a source hands to the engine for one sweep window: one thing seen (for logs, a group of
 * same-fingerprint events). Checkpointed between phases as JSON.
 *
 * The generic fields are typed; what only a kind understands lives in [attributes]. For logs:
 * `service`, `errorType`, `pattern`, `frames` (list), `sourceQuery`, `status`, read through the helpers
 * below (the log profile, [RuleGate], [Ranker] and the judge use them).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Candidate(
    val fingerprint: String,
    val sourceId: String,
    val sourceKind: SourceKind = SourceKind.DATADOG_LOGS,
    val title: String = "",
    val count: Long,
    val firstSeen: Instant,
    val lastSeen: Instant,
    @param:JsonAlias("samples") val evidence: List<EvidenceSample> = emptyList(),
    val attributes: Map<String, Any?> = emptyMap(),
    /** Key of the thing in its own system (source Jira ticket, TestRail case, supervised workflow). */
    val externalKey: String? = null,
    /** Filled by DEDUPE: id of the existing item this candidate belongs to. */
    val incidentId: String? = null,
    val reopened: Boolean = false,
    val isNew: Boolean = true,
    /** Filled by GATE (judge) and TRIAGE (judge). */
    val criticality: Double? = null,
    val criticalityReason: String? = null,
    val category: IncidentCategory = IncidentCategory.UNKNOWN,
    val categoryReason: String? = null,
    val impact: Double = 0.0,
    val critical: Boolean = false,
    val gateReason: String? = null,
    /**
     * Historical item to record silently as BASELINE. Set by the policy for tickets and GitHub runs, or by the Factory adapter
     * for failures in its first-read snapshot. Persisted in the GATHER checkpoint when the source supplies it.
     */
    val baseline: Boolean = false,
    /** Set by GATE when the readiness judge was asked about this ticket in this sweep (already sanity-checked). */
    val readiness: ReadinessAnswer? = null,
) {
    @get:JsonIgnore
    val service: String? get() = attributes["service"] as? String

    @get:JsonIgnore
    val errorType: String? get() = attributes["errorType"] as? String

    @get:JsonIgnore
    val pattern: String get() = attributes["pattern"] as? String ?: ""

    @get:JsonIgnore
    val frames: List<String> get() = (attributes["frames"] as? List<*>)?.filterIsInstance<String>().orEmpty()

    @get:JsonIgnore
    val sourceQuery: String? get() = attributes["sourceQuery"] as? String

    @get:JsonIgnore
    val status: String? get() = attributes["status"] as? String

    /**
     * What the readiness judge reads of a ticket candidate (Jira): its own words, already scrubbed by the source, all of
     * it untrusted data. The description is the first evidence.
     */
    fun ticketText(): TicketText = TicketText(
        summary = externalKey?.let { title.removePrefix("[$it]").trim() } ?: title,
        description = evidence.firstOrNull()?.message.orEmpty(),
        type = attributes["issueType"] as? String,
        priority = attributes["priority"] as? String,
        components = strings(attributes["components"]),
        labels = strings(attributes["labels"]),
    )

    private fun strings(value: Any?): List<String> = (value as? List<*>)?.filterIsInstance<String>().orEmpty()

    companion object {
        /** A group of log events: the log attributes go in [attributes]. */
        fun forLog(
            fingerprint: String,
            service: String?,
            errorType: String?,
            pattern: String,
            frames: List<String>,
            sourceId: String,
            sourceQuery: String,
            status: String?,
            count: Long,
            firstSeen: Instant,
            lastSeen: Instant,
            samples: List<EvidenceSample>,
        ) = Candidate(
            fingerprint = fingerprint,
            sourceId = sourceId,
            sourceKind = SourceKind.DATADOG_LOGS,
            title = "${service ?: "?"} · ${errorType ?: pattern.take(80)}",
            count = count,
            firstSeen = firstSeen,
            lastSeen = lastSeen,
            evidence = samples,
            attributes = mapOf(
                "service" to service,
                "errorType" to errorType,
                "pattern" to pattern,
                "frames" to frames,
                "sourceQuery" to sourceQuery,
                "status" to status,
            ),
        )
    }
}

/** The words of a ticket, as the readiness judge reads them (see [Candidate.ticketText]). */
data class TicketText(
    val summary: String,
    val description: String,
    val type: String?,
    val priority: String?,
    val components: List<String>,
    val labels: List<String>,
)

/**
 * The GATHER checkpoint (a checkpoint stored before the generalisation called the list `groups`). It is the EXACT result of the one read a sweep made: a resumed
 * sweep replays it (candidates, windows, counts, warnings and the cursors to apply) and never reads the sources again, so what was gathered is neither widened nor
 * lost by a crash between the checkpoint and the end of the phase.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class GatherResult(
    val events: Int,
    val truncatedSources: Int,
    val windowFrom: Instant,
    val windowTo: Instant,
    @param:JsonAlias("groups") val candidates: List<Candidate>,
    /** Fingerprints of known open items that are no longer in a source read entirely (ticket left the filter). */
    val gone: List<String> = emptyList(),
    /**
     * The cursor each source returned, by source id, applied to the watch AFTER this checkpoint is saved. A source with no new cursor is absent (an absent value
     * keeps the stored cursor, as a null always did). Optional with an empty default: a checkpoint saved before it existed replays with its candidates and moves no cursor.
     */
    val sourceCursors: Map<String, String?> = emptyMap(),
    /** What the sources said about the read (truncations, bounds), kept so that a replay says it again. Empty for a checkpoint saved before it existed. */
    val warnings: List<String> = emptyList(),
)
