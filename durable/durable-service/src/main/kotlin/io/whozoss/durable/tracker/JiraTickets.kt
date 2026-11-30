package io.whozoss.durable.tracker

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.pipeline.EvidenceBrief
import org.springframework.stereotype.Component

/** Either the ticket key, or why there is none (the action stays planned for the next sweep). */
data class TicketOutcome(val key: String?, val error: String? = null, val reused: Boolean = false)

/**
 * Either what the ticket is now ([ref]: the status reached, or "already …"; [status]: the status name when known),
 * or why it could not be moved ([error]).
 */
data class TransitionOutcome(val ref: String?, val error: String? = null, val status: String? = null)

/** Either what was done ([ref]), or why the comment was not posted ([error]: the action stays planned for the next sweep). */
data class CommentOutcome(val ref: String?, val error: String? = null)

interface TicketTracker {
    fun ensureTicket(watch: Watch, incident: WorkItem): TicketOutcome

    /** Moves the incident's ticket to [target]: a transition name or a target status name. Idempotent. */
    fun transition(watch: Watch, incident: WorkItem, target: String): TransitionOutcome

    /** Adds [text] (plain text) as a comment of the incident's ticket. Not idempotent by itself: the caller remembers it. */
    fun comment(watch: Watch, incident: WorkItem, text: String): CommentOutcome
}

/**
 * The incident's Jira ticket, created in code through [JiraApi] (AgentOS app tool calls, the watch owner's
 * credentials), with the evidence brief as description. No LLM fills the form.
 *
 * Idempotent across retries: every ticket carries the label [label] (fingerprint + reopen count), and the
 * project is searched for it before creating, so a sweep that died after Jira answered never opens a
 * second ticket for the same occurrence.
 */
@Component
class JiraTickets(
    properties: DurableProperties,
    private val api: JiraApi,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : TicketTracker {
    private val transitions = JiraTransitions(api)

    override fun transition(watch: Watch, incident: WorkItem, target: String): TransitionOutcome =
        transitions.transition(watch, incident, target)

    override fun comment(watch: Watch, incident: WorkItem, text: String): CommentOutcome {
        val key = incident.jiraKey ?: return CommentOutcome(null, "no Jira ticket yet")
        return when (val done = api.comment(watch.namespaceId, watch.owner, key, text)) {
            is JiraResult.Ok -> CommentOutcome("commented $key")
            is JiraResult.Failure -> CommentOutcome(null, done.describe("comment $key"))
        }
    }

    override fun ensureTicket(watch: Watch, incident: WorkItem): TicketOutcome {
        val project = watch.actions.jiraProjectKey?.takeIf { it.isNotBlank() }
            ?: return TicketOutcome(null, "no Jira project configured on the watch")
        val label = label(incident)

        val found = when (
            val search = api.search(
                watch.namespaceId, watch.owner,
                "project = \"$project\" AND labels = \"$label\" ORDER BY created DESC", 1,
            )
        ) {
            is JiraResult.Ok -> search.value
            is JiraResult.Failure -> return TicketOutcome(null, search.describe("search"))
        }
        found.issues.firstOrNull { it.key.startsWith("$project-", ignoreCase = true) }
            ?.let { return TicketOutcome(it.key, reused = true) }

        return when (
            val created = api.create(
                watch.namespaceId, watch.owner, project, settings.current().jiraIssueType,
                EvidenceBrief.title(incident), EvidenceBrief.body(incident, watch), listOf(LABEL, label),
            )
        ) {
            is JiraResult.Ok -> TicketOutcome(created.value)
            is JiraResult.Failure -> TicketOutcome(null, created.describe("create"))
        }
    }

    companion object {
        /** Every coday-durable ticket, for a JQL filter in Jira. */
        const val LABEL = "coday-durable"

        /** One label per incident occurrence: a regression gets a new ticket, a retry finds the same one. */
        fun label(incident: WorkItem): String = "durable-${incident.fingerprint.take(16)}-${incident.reopenCount}"
    }
}
