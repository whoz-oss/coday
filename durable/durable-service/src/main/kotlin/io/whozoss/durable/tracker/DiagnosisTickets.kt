package io.whozoss.durable.tracker

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.Watch
import org.springframework.stereotype.Component

/** What a search of a ticket by its occurrence label says. [Unknown]: the search itself failed, nothing is known about the ticket. */
sealed interface TicketLookup {
    data class Found(val key: String) : TicketLookup

    data object NotFound : TicketLookup

    data class Unknown(val error: String) : TicketLookup
}

/**
 * What a creation says. [NotCreated]: Jira (or AgentOS) refused the request BEFORE anything was created, so a retry cannot duplicate it.
 * [Unknown]: the outcome cannot be told (timeout, 5xx, an answer without a key): a ticket may exist, so the caller looks for its label before ever
 * creating again.
 */
sealed interface TicketCreation {
    data class Created(val key: String) : TicketCreation

    data class NotCreated(val error: String) : TicketCreation

    data class Unknown(val error: String) : TicketCreation
}

/**
 * The Jira ticket of a failure analysis, by an occurrence label. Kept apart from [TicketTracker] (whose tickets belong to log incidents and are
 * keyed on their fingerprint and reopen count) so the two never share a label or a code path.
 */
interface DiagnosisTickets {
    fun find(watch: Watch, project: String, label: String): TicketLookup

    fun create(watch: Watch, project: String, summary: String, body: String, labels: List<String>): TicketCreation
}

/** Through [JiraApi]: AgentOS app tool calls, as the watch owner, with the owner's Jira credential. No Jira token is held here. */
@Component
class JiraDiagnosisTickets(
    properties: DurableProperties,
    private val api: JiraApi,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) : DiagnosisTickets {

    override fun find(watch: Watch, project: String, label: String): TicketLookup {
        val result = try {
            api.search(watch.namespaceId, watch.owner, "project = \"$project\" AND labels = \"$label\" ORDER BY created DESC", 1)
        } catch (e: Exception) {
            return TicketLookup.Unknown("Jira: ${e.message}")
        }
        return when (result) {
            is JiraResult.Failure -> TicketLookup.Unknown(result.describe("search"))
            is JiraResult.Ok -> {
                val key = result.value.issues.firstOrNull { it.key.startsWith("$project-", ignoreCase = true) }?.key
                when {
                    key != null -> TicketLookup.Found(key)
                    // An answer we could not read is not "no ticket": a ticket may be in it.
                    !result.value.recognised -> TicketLookup.Unknown("Jira: the answer of the search was not understood")
                    else -> TicketLookup.NotFound
                }
            }
        }
    }

    override fun create(watch: Watch, project: String, summary: String, body: String, labels: List<String>): TicketCreation {
        val result = try {
            api.create(watch.namespaceId, watch.owner, project, settings.current().jiraIssueType, summary, body, labels)
        } catch (e: Exception) {
            return TicketCreation.Unknown("Jira: ${e.message}")
        }
        return when (result) {
            is JiraResult.Ok -> TicketCreation.Created(result.value)
            is JiraResult.Failure ->
                if (result.type in REFUSED_BEFORE_CREATING) TicketCreation.NotCreated(result.describe("create"))
                else TicketCreation.Unknown(result.describe("create"))
        }
    }

    private companion object {
        /** Failure types that mean the request was refused before Jira created anything (no credential, no tool, a 4xx). */
        val REFUSED_BEFORE_CREATING = setOf("AUTHORIZATION_REQUIRED", "TOOL_NOT_AVAILABLE", "NOT_CONFIGURED", "HTTP_CLIENT_ERROR", "UNAUTHORIZED")
    }
}
