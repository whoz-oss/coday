package io.whozoss.durable.tracker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties

/**
 * Jira Cloud REST API v3 through the AgentOS `HTTP_API` integration (default name `JIRA`, spec in
 * `agentos-config/specs/jira-cloud-v3.yaml`). The tool of an operation is `<integration>__<operationId>`; its payload is
 * one object holding the path / query parameters by name and the request body under `body`. The site is the
 * integration's `baseUrl`: no cloud id here.
 *
 * | Method | Tool | Payload |
 * |---|---|---|
 * | search | `searchIssues` | `{jql, fields: "summary,status,…", maxResults}` |
 * | issueStatus | `getIssue` | `{issueIdOrKey, fields: "status"}` |
 * | transitions | `getTransitions` | `{issueIdOrKey}` |
 * | transition | `doTransition` | `{issueIdOrKey, body: {transition: {id}}}` |
 * | comment | `addComment` | `{issueIdOrKey, body: {body: <ADF>}}` |
 * | create | `createIssue` | `{body: {fields: {project: {key}, issuetype: {name}, summary, description: <ADF>, labels}}}` |
 *
 * AgentOS renders the JSON of the API in `output` (a 201 is `Created\n<json>`, a 204 `No content`). It is read
 * strictly first (the exact shape of the API); only when that fails does the tolerant [JiraJson] have a go. An
 * answer cut by the integration's `maxResponseChars` is refused rather than guessed.
 */
class RestJiraApi(jira: DurableProperties.Jira, private val tools: AppTools) : JiraApi {
    private val integration = jira.integrationName
    private val json = JiraJson()
    private val mapper = ObjectMapper()

    override fun search(namespaceId: String, owner: String?, jql: String, maxResults: Int): JiraResult<ParsedSearch> {
        val result = call(namespaceId, owner, SEARCH, mapOf("jql" to jql, "fields" to JiraFields.CSV, "maxResults" to maxResults.coerceIn(1, MAX_PAGE)))
        if (!result.success) return result.asFailure()
        val root = strictRoot(result)
        val issues = root?.get("issues")
        if (root != null && issues != null && issues.isArray) {
            val more = root.path("isLast").let { it.isBoolean && !it.booleanValue() } ||
                root.path("nextPageToken").asText("").isNotBlank()
            return JiraResult.Ok(ParsedSearch(issues.mapNotNull { json.issue(it) }, recognised = true, more = more))
        }
        truncated(result, "search")?.let { return it }
        return JiraResult.Ok(json.search(result))
    }

    override fun issueStatus(namespaceId: String, owner: String?, issueKey: String): JiraResult<String?> {
        val result = call(namespaceId, owner, GET_ISSUE, mapOf("issueIdOrKey" to issueKey, "fields" to "status"))
        if (!result.success) return result.asFailure()
        val root = strictRoot(result)
        if (root != null && root.path("fields").isObject) return JiraResult.Ok(json.statusOf(root))
        truncated(result, "read the status")?.let { return it }
        return JiraResult.Ok(json.statusName(result))
    }

    override fun transitions(namespaceId: String, owner: String?, issueKey: String): JiraResult<List<JiraTransition>> {
        val result = call(namespaceId, owner, GET_TRANSITIONS, mapOf("issueIdOrKey" to issueKey))
        if (!result.success) return result.asFailure()
        val array = strictRoot(result)?.get("transitions")
        if (array != null && array.isArray) return JiraResult.Ok(array.mapNotNull { json.transition(it) })
        truncated(result, "read the transitions")?.let { return it }
        val tolerant = json.transitions(result)
        return if (tolerant.isNotEmpty()) {
            JiraResult.Ok(tolerant)
        } else {
            JiraResult.Failure(UNREADABLE, "no transitions list in the answer: ${result.text.take(120)}")
        }
    }

    override fun transition(namespaceId: String, owner: String?, issueKey: String, transitionId: String): JiraResult<Unit> =
        unit(call(namespaceId, owner, DO_TRANSITION, mapOf("issueIdOrKey" to issueKey, "body" to mapOf("transition" to mapOf("id" to transitionId)))))

    override fun comment(namespaceId: String, owner: String?, issueKey: String, text: String): JiraResult<Unit> =
        unit(call(namespaceId, owner, ADD_COMMENT, mapOf("issueIdOrKey" to issueKey, "body" to mapOf("body" to AdfText.document(text)))))

    override fun create(
        namespaceId: String,
        owner: String?,
        project: String,
        issueType: String,
        summary: String,
        descriptionMarkdownOrText: String,
        labels: List<String>,
    ): JiraResult<String> {
        val fields = mapOf(
            "project" to mapOf("key" to project),
            "issuetype" to mapOf("name" to issueType),
            "summary" to summary,
            "description" to AdfText.document(descriptionMarkdownOrText),
            "labels" to labels,
        )
        val result = call(namespaceId, owner, CREATE_ISSUE, mapOf("body" to mapOf("fields" to fields)))
        if (!result.success) return result.asFailure()
        // Only a key of the project asked for: a ticket answered under another project is never taken for ours.
        strictRoot(result)?.path("key")?.textValue()
            ?.takeIf { JiraJson.KEY.matches(it) && it.startsWith("$project-", ignoreCase = true) }
            ?.let { return JiraResult.Ok(it) }
        val found = Regex("\\b${Regex.escape(project)}-\\d+\\b", RegexOption.IGNORE_CASE).find(result.text)?.value
        return found?.let { JiraResult.Ok(it) }
            ?: JiraResult.Failure(NO_ISSUE_KEY, "Jira answered without a $project issue key: ${result.text.take(200)}")
    }

    private fun call(namespaceId: String, owner: String?, operationId: String, payload: Map<String, Any?>): AppToolResult =
        tools.call(namespaceId, owner, "${integration}__$operationId", payload)

    private fun unit(result: AppToolResult): JiraResult<Unit> = if (result.success) JiraResult.Ok(Unit) else result.asFailure()

    /**
     * The JSON object of the answer: its structured output, else its text (a leading `Created` / `Accepted` line, which
     * AgentOS puts before the body of a 201 / 202, is dropped). Null when the answer is anything else.
     */
    private fun strictRoot(result: AppToolResult): JsonNode? {
        result.structuredOutput?.takeIf { it.isObject }?.let { return it }
        val text = result.output.trim().let { STATUS_LINE.find(it)?.let { m -> it.removeRange(m.range).trim() } ?: it }
        if (!text.startsWith("{")) return null
        return runCatching { mapper.readTree(text) }.getOrNull()?.takeIf { it.isObject }
    }

    /** A cut answer (`maxResponseChars` of the integration) is not complete: never guessed at. */
    private fun truncated(result: AppToolResult, what: String): JiraResult.Failure? =
        if (TRUNCATION_MARKER in result.output) {
            JiraResult.Failure(
                TRUNCATED,
                "the answer to $what was cut by AgentOS: raise maxResponseChars of the $integration integration or lower durable.jira.max-results",
            )
        } else {
            null
        }

    companion object {
        const val TRUNCATED = "TRUNCATED_ANSWER"
        const val UNREADABLE = "UNREADABLE_ANSWER"
        const val NO_ISSUE_KEY = "NO_ISSUE_KEY"
        private const val SEARCH = "searchIssues"
        private const val GET_ISSUE = "getIssue"
        private const val GET_TRANSITIONS = "getTransitions"
        private const val DO_TRANSITION = "doTransition"
        private const val ADD_COMMENT = "addComment"
        private const val CREATE_ISSUE = "createIssue"
        private const val MAX_PAGE = 100
        private const val TRUNCATION_MARKER = "[truncated:"
        private val STATUS_LINE = Regex("^(Created|Accepted|No content)[ \\t]*\\r?\\n")
    }
}
