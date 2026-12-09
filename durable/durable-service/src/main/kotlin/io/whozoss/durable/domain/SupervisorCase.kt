package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

/**
 * A context rotation of the supervisor case whose handoff post MAY have been emitted: it is stored BEFORE the post (write-ahead), so a restart or a
 * lost answer can never lead to a second post. It is cleared only when the post is confirmed (or its marker found in the new case), or when AgentOS
 * certainly refused it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class PendingRotation(
    val toGeneration: Int,
    val newCaseId: String,
    /** `[durable-handoff:<base>:<generation>]`: what is looked for in the new case to know the post landed. */
    val marker: String,
    /** The exact text posted to the new case (handoff + the message that triggered the rotation): it is never rebuilt, so nothing is lost nor changed. */
    val content: String,
    /**
     * Stable key of what triggered the renewal (the raw text of the user's message, the `[durable-sweep:<id>]` marker, the failure notice). The trigger is
     * already INSIDE [content]: once the renewal settles, a call carrying the same key is the same request again and is not posted a second time.
     */
    val triggerKey: String?,
    val createdAt: Instant,
)

/**
 * Which AgentOS case is the supervisor's current one, for one base case (the legacy deterministic id, generation 0). [version] is a compare-and-set
 * counter: 0 = nothing stored yet. Generation n > 0 has a deterministic id too (see `RunSequencingService`), the old cases are never touched.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class SupervisorCaseState(
    val baseCaseId: String,
    val version: Long = 0,
    val generation: Int = 0,
    val caseId: String,
    /** Oldest first; index = generation. The current case is NOT in the list. */
    val previousCaseIds: List<String> = emptyList(),
    val pending: PendingRotation? = null,
    val updatedAt: Instant? = null,
)
