package io.whozoss.durable.tracker

import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem

/**
 * Moves a ticket to a target, through [JiraApi] (AgentOS app tool calls, with the watch owner's connection): the
 * available transitions, then one of them. The target is a transition name OR a target status name (`to.name`),
 * matched case-insensitively.
 *
 * Idempotent: a ticket already in the target status is settled without any transition call; a transition that
 * does not exist from the current status is an explicit error listing the available ones (the action stays
 * planned for the next sweep).
 */
internal class JiraTransitions(private val jira: JiraApi) {
    fun transition(watch: Watch, incident: WorkItem, target: String): TransitionOutcome {
        val key = incident.jiraKey ?: return TransitionOutcome(null, "no Jira ticket yet")
        val wanted = target.trim()
        if (wanted.isEmpty()) return TransitionOutcome(null, "no transition target configured")

        // The status read by the last sweep (refreshed at every GATHER for a Jira source); else read it now.
        val known = (incident.attributes["status"] as? String)?.takeIf { incident.sourceKind == SourceKind.JIRA }
        val current = known ?: currentStatus(watch, key)
        if (current.equals(wanted, ignoreCase = true)) return TransitionOutcome("already $current", status = current)

        val available = when (val listed = jira.transitions(watch.namespaceId, watch.owner, key)) {
            is JiraResult.Ok -> listed.value
            is JiraResult.Failure -> return TransitionOutcome(null, listed.describe("read the transitions of $key"))
        }
        val match = available.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
            ?: available.firstOrNull { it.to.equals(wanted, ignoreCase = true) }

        if (match == null) {
            val options = available.joinToString { t -> t.name + (t.to?.let { " → $it" } ?: "") }.ifBlank { "none" }
            return TransitionOutcome(
                null,
                "Jira ticket $key has no transition named or leading to \"$wanted\"" +
                    (current?.let { " (status: $it)" } ?: "") + "; available: $options",
            )
        }

        when (val done = jira.transition(watch.namespaceId, watch.owner, key, match.id)) {
            is JiraResult.Ok -> Unit
            is JiraResult.Failure -> return TransitionOutcome(null, done.describe("transition $key to \"$wanted\""))
        }
        return TransitionOutcome(match.to ?: match.name, status = match.to)
    }

    private fun currentStatus(watch: Watch, key: String): String? =
        when (val issue = jira.issueStatus(watch.namespaceId, watch.owner, key)) {
            is JiraResult.Ok -> issue.value
            is JiraResult.Failure -> null
        }
}
