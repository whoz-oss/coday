package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.ReadinessAnswer
import io.whozoss.durable.domain.ReadinessCriterion
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import java.security.MessageDigest

/**
 * The readiness analysis of a Jira ticket (profile TICKET), kept in the item's `attributes` so that the whole state is
 * on the item and the planner derives its actions from it:
 *
 * - [CONTENT_HASH]: fingerprint of the ticket's summary + description, set by the source at every read;
 * - [READINESS_HASH]: the [CONTENT_HASH] the last verdict was about (a NEEDS_INFO item is judged again when the two differ);
 * - [VERDICT], [MISSING], [REASON]: that last verdict;
 * - [COMMENTED_HASH], [NOTIFIED_HASH]: the [READINESS_HASH] the Jira comment / the Slack message were sent for
 *   (at most one of each per content hash).
 */
object Readiness {
    const val CONTENT_HASH = "contentHash"
    const val READINESS_HASH = "readinessHash"
    const val VERDICT = "readinessVerdict"
    const val MISSING = "readinessMissing"
    const val REASON = "readinessReason"
    const val COMMENTED_HASH = "commentedHash"
    const val NOTIFIED_HASH = "notifiedHash"

    /**
     * Set by a source that could not read the WHOLE text of an item (a GitHub issue whose comments exceed the pages read, or whose body
     * was cut): readiness is then never concluded from it (see TicketTriagePolicy), whatever the judge would say of the part it saw.
     */
    const val DETAIL_PARTIAL = "detailPartial"

    /**
     * Set by the issue policy on every GitHub issue it gates: true while somebody is assigned to it (and the search does not ask for
     * assignees), so the planner starts no run and tells nothing about an issue somebody else is already on.
     */
    const val ASSIGNMENT_HOLD = "assignmentHold"

    /** Set on an item when the readiness judge was asked for it and could not answer (API error, budget): retried on the next sweep. */
    const val UNJUDGED = "readinessUnjudged"

    /**
     * Fingerprint of what a human can edit in a ticket to complete it: summary + description, whitespace-insensitive.
     * Deliberately not Jira's `updated`: our own comment changes it.
     */
    fun contentHash(summary: String, description: String?): String {
        val text = (summary + "\u0000" + description.orEmpty()).replace(Regex("\\s+"), " ").trim()
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(HASH_LENGTH)
    }

    /** The content hash the item's last verdict is about (empty when the source gave none). */
    fun hashOf(item: WorkItem): String = item.attributes[READINESS_HASH] as? String ?: ""

    /**
     * The judge's word, checked by the code ("code decides thresholds"): only the criteria the watch has count, and the
     * verdict follows from them: a required criterion missing = INCOMPLETE, else READY (whatever the judge wrote: READY
     * = every required criterion is provided, nothing else). NOT_A_BUG stands as it is.
     */
    fun normalize(answer: ReadinessAnswer, criteria: List<ReadinessCriterion>): ReadinessAnswer {
        if (answer.verdict == ReadinessVerdict.NOT_A_BUG) return answer.copy(missing = emptyList())
        val required = criteria.filter { it.required }.map { it.id }.toSet()
        val known = criteria.map { it.id }.toSet()
        val missing = answer.missing.filter { it in known }.distinct()
        val verdict = if (missing.any { it in required }) ReadinessVerdict.INCOMPLETE else ReadinessVerdict.READY
        return answer.copy(verdict = verdict, missing = missing)
    }

    /** What the item lacks, by the descriptions of the watch's criteria (an id the watch no longer has is shown as is). */
    fun missingDescriptions(watch: Watch, item: WorkItem): List<String> {
        val byId = watch.rules.readiness.criteria.associateBy { it.id }
        return (item.attributes[MISSING] as? List<*>).orEmpty().filterIsInstance<String>()
            .map { id -> byId[id]?.description?.takeIf { it.isNotBlank() } ?: id }
    }

    /**
     * The Jira comment that asks for what an incomplete ticket lacks: French, short, signed. Only the watch's own
     * criteria texts go into it: nothing of the ticket, nothing the judge wrote.
     */
    fun comment(watch: Watch, item: WorkItem): String = buildString {
        appendLine("Bonjour, ce ticket ne peut pas encore être traité automatiquement. Il manque :")
        missingDescriptions(watch, item).forEach { appendLine("- $it") }
        appendLine()
        appendLine("Merci de compléter la description : le ticket sera réanalysé dès qu'elle change.")
        appendLine()
        append("— coday-durable")
    }

    private const val HASH_LENGTH = 16
}
