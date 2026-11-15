package io.whozoss.durable.tracker

import io.whozoss.durable.agentos.AppToolResult

/**
 * What the pipeline needs from Jira, whatever carries it: the Jira Cloud REST API v3 exposed by an AgentOS `HTTP_API`
 * integration ([RestJiraApi], default), or the Atlassian MCP server ([McpJiraApi]); `durable.jira.mode` picks one.
 *
 * Every call runs for [owner] (the watch owner: his connection / credential in AgentOS) in [namespaceId], and never
 * throws for a Jira or AgentOS refusal: it answers [JiraResult.Failure] with AgentOS's error type and message.
 * Nothing here holds a Jira token.
 */
interface JiraApi {
    /** The tickets of [jql] (at most [maxResults]), with the fields the pipeline reads. */
    fun search(namespaceId: String, owner: String?, jql: String, maxResults: Int): JiraResult<ParsedSearch>

    /** The status name of a ticket (null when the answer carries none). */
    fun issueStatus(namespaceId: String, owner: String?, issueKey: String): JiraResult<String?>

    /** The transitions available from the ticket's current status. */
    fun transitions(namespaceId: String, owner: String?, issueKey: String): JiraResult<List<JiraTransition>>

    /** Applies one of [transitions] by its id. */
    fun transition(namespaceId: String, owner: String?, issueKey: String, transitionId: String): JiraResult<Unit>

    /** Adds a comment (plain text; converted to what the carrier expects). */
    fun comment(namespaceId: String, owner: String?, issueKey: String, text: String): JiraResult<Unit>

    /**
     * Creates a ticket and answers its key. [descriptionMarkdownOrText] is plain text with optional ``` fenced blocks,
     * converted to what the carrier expects (Atlassian Document Format for REST).
     */
    fun create(
        namespaceId: String,
        owner: String?,
        project: String,
        issueType: String,
        summary: String,
        descriptionMarkdownOrText: String,
        labels: List<String>,
    ): JiraResult<String>
}

/** The value, or why there is none. */
sealed interface JiraResult<out T> {
    data class Ok<out T>(val value: T) : JiraResult<T>

    /** [type] and [message] are AgentOS's (`AUTHORIZATION_REQUIRED`, `HTTP_CLIENT_ERROR`, `UNAUTHORIZED`, …) or ours. */
    data class Failure(val type: String?, val message: String?) : JiraResult<Nothing> {
        /** One line for a sweep error or a log: `Jira: could not <action> (TYPE): message`. */
        fun describe(action: String): String =
            "Jira: could not $action${type?.let { " ($it)" } ?: ""}: ${message?.take(300) ?: "no detail"}"
    }
}

internal fun AppToolResult.asFailure(): JiraResult.Failure =
    JiraResult.Failure(errorType, errorMessage ?: output.takeIf { it.isNotBlank() }?.take(300))

/** The ticket fields every search asks for (the readiness judge reads the type, the components and the labels). */
internal object JiraFields {
    val LIST = listOf("summary", "status", "priority", "assignee", "description", "issuetype", "components", "labels", "created", "updated")
    val CSV: String = LIST.joinToString(",")
}
