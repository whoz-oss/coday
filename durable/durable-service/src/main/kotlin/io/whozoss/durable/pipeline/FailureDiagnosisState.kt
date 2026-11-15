package io.whozoss.durable.pipeline

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/** Where the architect analysis of one failed execution is. QUEUED -> STARTING -> ANALYSING -> DIAGNOSED, or UNAVAILABLE (a degraded, explicit end). */
enum class DiagnosisPhase { QUEUED, STARTING, ANALYSING, DIAGNOSED, UNAVAILABLE }

/** What the architect concluded, after the code checked it against the evidence (see [ArchitectAnswers]). */
enum class DiagnosisClass { TECHNICAL, NON_TECHNICAL, UNCERTAIN }

/**
 * The Jira ticket of a technical diagnosis. NONE: none is wanted (or none is needed). PENDING: wanted, not created yet. UNCERTAIN: a create was sent
 * and its outcome is unknown (a ticket may exist: it is looked up by its label before any other create). CREATED: [FailureDiagnosisState.ticketKey]
 * is the ticket. FAILED: given up after the attempts, said so in the Slack summary.
 */
enum class TicketPhase { NONE, PENDING, UNCERTAIN, CREATED, FAILED }

/**
 * The whole durable state of the failure analysis of ONE failed execution, kept in the item's `attributes` (key [KEY]): the architect case id (a
 * deterministic id, so a case is never opened twice for the same failure), what it concluded, the ticket, whether the summary went. Every transition
 * is saved, so a restart resumes from here and never repeats a step that was done. Instants are ISO text (the document stays plain JSON).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FailureDiagnosisState(
    val caseId: String,
    /** The Jira label of this failure occurrence, searched before any create. */
    val label: String,
    val phase: DiagnosisPhase = DiagnosisPhase.QUEUED,
    val agent: String? = null,
    /** When the analysis took its place in the budget (QUEUED -> STARTING): what the daily limit counts, even if the case never opens. */
    val startedAt: String? = null,
    /** When the question was confirmed delivered to the architect: what the analysis timeout counts from. */
    val postedAt: String? = null,
    /** Set when the message POST gave no clear answer: it is NEVER sent again, only its marker is looked for after a delay. */
    val postUncertainSince: String? = null,
    /** Looks for the marker of an unconfirmed message that found nothing (bounded, then the analysis is reported unavailable). */
    val postChecks: Int = 0,
    /** The architect agent was found, by exact name, among the enabled agents of the namespace (AgentOS would otherwise fall back to another agent). */
    val agentVerified: Boolean = false,
    val startAttempts: Int = 0,
    val lastError: String? = null,
    val pendingNoticeSent: Boolean = false,
    /** What the architect is shown (scrubbed, numbered); cut down to the lines it cited once diagnosed. */
    val evidence: String = "",
    val evidenceIds: List<String> = emptyList(),
    val evidenceComplete: Boolean = false,
    val evidenceNotes: List<String> = emptyList(),
    val classification: DiagnosisClass? = null,
    val summary: String? = null,
    val cause: String? = null,
    /** True only when the architect said it is established, cited evidence for it, and the evidence was complete. Else the cause is a hypothesis. */
    val causeEstablished: Boolean = false,
    val remediation: String? = null,
    val evidenceRefs: List<String> = emptyList(),
    /** What the code changed in the architect's answer (references dropped, a claim downgraded). */
    val groundingNotes: List<String> = emptyList(),
    val unavailableReason: String? = null,
    val ticket: TicketPhase = TicketPhase.NONE,
    val ticketKey: String? = null,
    val ticketAttempts: Int = 0,
    val ticketUncertainSince: String? = null,
    /** A create was (or may have been) sent: a ticket may exist, so NO other create is ever sent for this failure, only searches by its label. */
    val ticketMayExist: Boolean = false,
    /** Searches by label, after that create, that found nothing (the Jira index may lag): bounded, then reported for manual reconciliation. */
    val ticketSearchesEmpty: Int = 0,
    val ticketNote: String? = null,
    val summarySent: Boolean = false,
) {
    fun toAttributes(attributes: Map<String, Any?>): Map<String, Any?> =
        attributes + (KEY to MAPPER.convertValue(this, object : TypeReference<Map<String, Any?>>() {}))

    companion object {
        const val KEY = "failureDiagnosis"
        private val MAPPER = jacksonObjectMapper()

        /** The state stored on an item, or null when there is none (or it is unreadable: then the analysis starts over, safely, on the same case id). */
        fun of(attributes: Map<String, Any?>): FailureDiagnosisState? =
            (attributes[KEY] as? Map<*, *>)?.let { runCatching { MAPPER.convertValue(it, FailureDiagnosisState::class.java) }.getOrNull() }
    }
}
