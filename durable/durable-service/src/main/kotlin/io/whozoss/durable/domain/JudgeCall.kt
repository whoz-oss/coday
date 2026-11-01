package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

/** One priced judge call, stored in the ledger (pi-durable's jev_calls). */
@JsonIgnoreProperties(ignoreUnknown = true)
data class JudgeCall(
    val id: String,
    val sweepId: String?,
    val incidentFingerprint: String?,
    val command: String,
    val version: String,
    val model: String,
    val tokensIn: Long,
    val tokensOut: Long,
    val usd: Double,
    val ok: Boolean,
    val answer: String?,
    val error: String? = null,
    val at: Instant,
)
