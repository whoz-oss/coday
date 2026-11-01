package io.whozoss.durable.tracker

import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.pipeline.EvidenceBrief
import org.springframework.stereotype.Component

/** Either the ticket key, or why there is none (the action stays planned for the next sweep). */
data class TicketOutcome(val key: String?, val error: String? = null, val reused: Boolean = false)

interface TicketTracker {
    fun ensureTicket(watch: Watch, incident: Incident): TicketOutcome
}

/**
 * The incident's Jira ticket, created in code through the namespace's Atlassian integration (AgentOS app
 * tool calls), with the evidence brief as description. No LLM fills the form.
 *
 * Idempotent across retries: every ticket carries the label [label] (fingerprint + reopen count), and the
 * project is searched for it before creating, so a sweep that died after Jira answered never opens a
 * second ticket for the same occurrence.
 */
@Component
class JiraTickets(
    properties: DurableProperties,
    private val tools: AppTools,
) : TicketTracker {
    private val jira = properties.jira

    override fun ensureTicket(watch: Watch, incident: Incident): TicketOutcome {
        val project = watch.actions.jiraProjectKey?.takeIf { it.isNotBlank() }
            ?: return TicketOutcome(null, "no Jira project configured on the watch")
        if (jira.cloudId.isBlank()) return TicketOutcome(null, "DURABLE_JIRA_CLOUD_ID is not set")
        val label = label(incident)
        val keyPattern = Regex("\\b${Regex.escape(project)}-\\d+\\b")

        val search = tools.call(
            watch.namespaceId, watch.owner, jira.searchTool,
            mapOf(
                "cloudId" to jira.cloudId,
                "jql" to "project = \"$project\" AND labels = \"$label\" ORDER BY created DESC",
                "fields" to listOf("summary", "status"),
                "maxResults" to 1,
            ),
        )
        if (!search.success) return TicketOutcome(null, failure("search", search.errorType, search.errorMessage))
        keyPattern.find(search.text)?.let { return TicketOutcome(it.value, reused = true) }

        val created = tools.call(
            watch.namespaceId, watch.owner, jira.createTool,
            mapOf(
                "cloudId" to jira.cloudId,
                "projectKey" to project,
                "issueTypeName" to jira.issueType,
                "summary" to EvidenceBrief.title(incident),
                "description" to EvidenceBrief.body(incident, watch),
                "additional_fields" to mapOf("labels" to listOf(LABEL, label)),
            ),
        )
        if (!created.success) return TicketOutcome(null, failure("create", created.errorType, created.errorMessage))
        return keyPattern.find(created.text)?.let { TicketOutcome(it.value) }
            ?: TicketOutcome(null, "Jira answered without a $project issue key: ${created.text.take(200)}")
    }

    private fun failure(step: String, type: String?, message: String?) =
        "Jira $step failed${type?.let { " ($it)" } ?: ""}: ${message?.take(300) ?: "no detail"}"

    companion object {
        /** Every coday-durable ticket, for a JQL filter in Jira. */
        const val LABEL = "coday-durable"

        /** One label per incident occurrence: a regression gets a new ticket, a retry finds the same one. */
        fun label(incident: Incident): String = "durable-${incident.fingerprint.take(16)}-${incident.reopenCount}"
    }
}
