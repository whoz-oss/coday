package io.whozoss.durable.pipeline

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/**
 * A compact digest of what a ticket's implementation plan touches, extracted in code and BOUNDED (at most a dozen files, a dozen modules, a 200 character
 * summary) so that the supervisor, whether it is code or an agent, never has to carry the whole ticket in its context window.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Footprint(
    val modules: List<String> = emptyList(),
    val files: List<String> = emptyList(),
    val summary: String = "",
) {
    @get:JsonIgnore
    val isEmpty: Boolean get() = modules.isEmpty() && files.isEmpty() && summary.isBlank()
}

/** One answer a [SequencingQuestion] accepts: [id] is one of [SequencingChoice]. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SequencingOption(val id: String, val label: String)

/**
 * A question the supervisor asks the user (`THE AGENT ASKS` in the cockpit): an overlap it cannot settle alone, or a blocker that failed.
 * While it is open ([answeredChoice] is null) the item is held.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SequencingQuestion(
    val id: String,
    val prompt: String,
    val options: List<SequencingOption> = emptyList(),
    val answeredChoice: String? = null,
    val answeredAt: String? = null,
) {
    @get:JsonIgnore
    val open: Boolean get() = answeredChoice == null
}

/**
 * One failed Factory attempt of an item, as the sweep saw it: kept so the supervisor can tell a second failure with the same cause (stop
 * retrying, ask a human) from a new one. [reason] is Factory's text, untrusted, stored bounded.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FailedAttempt(val workflowId: String, val reason: String, val at: String)

/** The answers of a [SequencingQuestion]. */
object SequencingChoice {
    /** Keep (or put) the item behind its blocker(s), until their pull request is merged. */
    const val SEQUENCE = "SEQUENCE"

    /** Forget the blockers: the item runs at the next sweep. */
    const val PARALLEL = "PARALLEL"

    /** Stop following the item. */
    const val MUTE = "MUTE"

    /** Reopen the failed item and start a fresh Factory workflow run on the next sweep. */
    const val RETRY = "RETRY"

    /** The spellings accepted from the cockpit and from a message: `HOLD` keeps holding, `UNBLOCK` runs in parallel, `RETRY` / `REOPEN` retries. */
    fun normalize(raw: String?): String? = when (raw?.trim()?.uppercase()) {
        SEQUENCE, "HOLD" -> SEQUENCE
        PARALLEL, "UNBLOCK" -> PARALLEL
        MUTE -> MUTE
        RETRY, "REOPEN" -> RETRY
        else -> null
    }
}

/**
 * The sequencing of ONE ready item, kept in the item's `attributes` (key [KEY]) like [FailureDiagnosisState]: what it touches ([footprint]), which items
 * must merge before it starts ([waitForIds] and [waitForKeys], the same blockers by id and by readable key), why ([reason]), the open question if any,
 * and when and in which supervisor case it was decided. [manual] is set once a human decided (an answer, an "after" or "unblock" command): the
 * supervisor then never changes the decision by itself, whatever it sees. Instants are ISO text (the document stays plain JSON).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class RunSequencingState(
    val footprint: Footprint = Footprint(),
    val waitForIds: List<String> = emptyList(),
    val waitForKeys: List<String> = emptyList(),
    val reason: String? = null,
    val question: SequencingQuestion? = null,
    val decidedAt: String? = null,
    val caseId: String? = null,
    val manual: Boolean = false,
    /**
     * True when several ready items arrived together in a single sweep and this item is held until the Supervisor
     * orders or releases it via `sequence_item` (or the user answers/unblocks it).
     */
    val awaitingSupervisorOrder: Boolean = false,
    /** The last failed attempts, oldest first, at most [MAX_FAILED_ATTEMPTS]: one per workflow, survives reopen and retry. */
    val failedAttempts: List<FailedAttempt> = emptyList(),
) {
    fun toAttributes(attributes: Map<String, Any?>): Map<String, Any?> =
        attributes + (KEY to MAPPER.convertValue(this, object : TypeReference<Map<String, Any?>>() {}))

    companion object {
        const val KEY = "sequencing"
        const val MAX_FAILED_ATTEMPTS = 3
        private val MAPPER = jacksonObjectMapper()

        /** The state stored on an item, or null when there is none (or it is unreadable: the item is then simply not sequenced). */
        fun of(attributes: Map<String, Any?>): RunSequencingState? =
            (attributes[KEY] as? Map<*, *>)?.let { runCatching { MAPPER.convertValue(it, RunSequencingState::class.java) }.getOrNull() }
    }
}
