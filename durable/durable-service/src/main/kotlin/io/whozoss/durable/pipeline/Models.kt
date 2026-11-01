package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.LogSample
import java.time.Instant

/** A group of same-fingerprint events of one sweep window. Checkpointed between phases as JSON. */
data class LogGroup(
    val fingerprint: String,
    val service: String?,
    val errorType: String?,
    val pattern: String,
    val frames: List<String>,
    val sourceId: String,
    val sourceQuery: String,
    val status: String?,
    val count: Long,
    val firstSeen: Instant,
    val lastSeen: Instant,
    val samples: List<LogSample>,
    /** Filled by DEDUPE: id of the existing incident this group belongs to. */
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
)

data class GatherResult(
    val events: Int,
    val truncatedSources: Int,
    val windowFrom: Instant,
    val windowTo: Instant,
    val groups: List<LogGroup>,
)
