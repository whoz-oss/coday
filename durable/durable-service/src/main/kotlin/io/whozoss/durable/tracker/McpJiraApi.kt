package io.whozoss.durable.tracker

import io.whozoss.durable.agentos.AgentOsAppTools
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties

/**
 * The Atlassian MCP server (Rovo, `https://mcp.atlassian.com/v1/mcp`) through the AgentOS integration of that name
 * (`durable.jira.mode: mcp`, default name `ATLASSIAN`), kept behind [JiraApi]. The tool names and payloads below were
 * verified against the live server (every tool schema has `additionalProperties: false`: an unknown key is refused with
 * INVALID_INPUT). The tool of an operation is `<integration>__<operation>`; every payload carries `cloudId`
 * (`durable.jira.cloud-id`, cloud id or site host, required). Answers are read by the tolerant [JiraJson]: the server
 * wraps them in a `{"data": {...}}` envelope, which it sees through.
 *
 * | Method | Tool | Payload |
 * |---|---|---|
 * | search | `searchJiraIssuesUsingJql` | `{cloudId, jql, fields: [..], maxResults}` |
 * | issueStatus | `getJiraIssue` | `{cloudId, issueIdOrKey, fields: ["status"]}` |
 * | transitions | `getJiraIssue` (no list tool exists) | `{cloudId, issueIdOrKey, fields: ["status"], expand: "transitions"}` |
 * | transition | `transitionJiraIssue` | `{cloudId, issueIdOrKey, transitionId}` |
 * | comment | `addOrEditJiraIssueComment` | `{cloudId, issueIdOrKey, commentBody, contentFormat: "markdown"}` |
 * | create | `createJiraIssue` | `{cloudId, projectKey, summary, issueType, description, contentFormat: "markdown", labels}` |
 *
 * Not verified live: the answer of `getJiraIssue` with `expand: "transitions"` is assumed to carry Jira's standard
 * `transitions` array (`{id, name, to: {name}}`), and the shape of the `createJiraIssue` / `transitionJiraIssue` answers
 * is only searched for the issue key (create) or ignored (transition).
 */
class McpJiraApi(private val jira: DurableProperties.Jira, private val tools: AppTools) : JiraApi {
    private val integration = jira.integrationName
    private val json = JiraJson()

    override fun search(namespaceId: String, owner: String?, jql: String, maxResults: Int): JiraResult<ParsedSearch> {
        val cloudId = cloudId() ?: return notConfigured()
        val result = call(
            namespaceId, owner, "searchJiraIssuesUsingJql",
            mapOf("cloudId" to cloudId, "jql" to jql, "fields" to JiraFields.LIST, "maxResults" to maxResults),
        )
        return if (result.success) JiraResult.Ok(json.search(result)) else result.asFailure()
    }

    override fun issueStatus(namespaceId: String, owner: String?, issueKey: String): JiraResult<String?> {
        val cloudId = cloudId() ?: return notConfigured()
        val result = call(namespaceId, owner, "getJiraIssue", mapOf("cloudId" to cloudId, "issueIdOrKey" to issueKey, "fields" to listOf("status")))
        return if (result.success) JiraResult.Ok(json.statusName(result)) else result.asFailure()
    }

    override fun transitions(namespaceId: String, owner: String?, issueKey: String): JiraResult<List<JiraTransition>> {
        val cloudId = cloudId() ?: return notConfigured()
        // No tool lists transitions: Jira's own `expand=transitions` on the issue does.
        val result = call(
            namespaceId, owner, "getJiraIssue",
            mapOf("cloudId" to cloudId, "issueIdOrKey" to issueKey, "fields" to listOf("status"), "expand" to "transitions"),
        )
        if (!result.success) return result.asFailure()
        val found = json.transitions(result)
        return if (found.isNotEmpty()) {
            JiraResult.Ok(found)
        } else {
            JiraResult.Failure(RestJiraApi.UNREADABLE, "no transitions list in the answer: ${result.text.take(120)}")
        }
    }

    override fun transition(namespaceId: String, owner: String?, issueKey: String, transitionId: String): JiraResult<Unit> {
        val cloudId = cloudId() ?: return notConfigured()
        return unit(
            call(
                namespaceId, owner, "transitionJiraIssue",
                mapOf("cloudId" to cloudId, "issueIdOrKey" to issueKey, "transitionId" to transitionId),
            ),
        )
    }

    override fun comment(namespaceId: String, owner: String?, issueKey: String, text: String): JiraResult<Unit> {
        val cloudId = cloudId() ?: return notConfigured()
        return unit(
            call(
                namespaceId, owner, "addOrEditJiraIssueComment",
                mapOf("cloudId" to cloudId, "issueIdOrKey" to issueKey, "commentBody" to text, "contentFormat" to "markdown"),
            ),
        )
    }

    override fun create(
        namespaceId: String,
        owner: String?,
        project: String,
        issueType: String,
        summary: String,
        descriptionMarkdownOrText: String,
        labels: List<String>,
    ): JiraResult<String> {
        val cloudId = cloudId() ?: return notConfigured()
        val result = call(
            namespaceId, owner, "createJiraIssue",
            mapOf(
                "cloudId" to cloudId,
                "projectKey" to project,
                "issueType" to issueType,
                "summary" to summary,
                "description" to descriptionMarkdownOrText,
                "contentFormat" to "markdown",
                "labels" to labels,
            ),
        )
        if (!result.success) return result.asFailure()
        val found = Regex("\\b${Regex.escape(project)}-\\d+\\b", RegexOption.IGNORE_CASE).find(result.text)?.value
        return found?.let { JiraResult.Ok(it) }
            ?: JiraResult.Failure(RestJiraApi.NO_ISSUE_KEY, "Jira answered without a $project issue key: ${result.text.take(200)}")
    }

    private fun cloudId(): String? = jira.cloudId.trim().takeIf { it.isNotEmpty() }

    private fun notConfigured() =
        JiraResult.Failure(AgentOsAppTools.NOT_CONFIGURED, "DURABLE_JIRA_CLOUD_ID is not set (required when durable.jira.mode=mcp)")

    private fun call(namespaceId: String, owner: String?, operation: String, payload: Map<String, Any?>): AppToolResult =
        tools.call(namespaceId, owner, "${integration}__$operation", payload)

    private fun unit(result: AppToolResult): JiraResult<Unit> = if (result.success) JiraResult.Ok(Unit) else result.asFailure()
}
