package io.whozoss.durable.tracker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import java.util.concurrent.ConcurrentHashMap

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
class RestJiraApi(
    private val jira: DurableProperties.Jira,
    private val tools: AppTools,
    private val settings: DurableSettingsService? = null,
) : JiraApi {
    private fun integration(): String = settings?.current()?.jiraIntegration?.trim().takeUnless { it.isNullOrBlank() } ?: jira.integrationName
    private val json = JiraJson()
    private val mapper = ObjectMapper()
    private val yaml = YAMLMapper()
    private val searchVariants = ConcurrentHashMap<String, SearchVariant>()

    private enum class SearchVariant {
        /** `GET /rest/api/3/search/jql` (`operationId: searchIssues`, query params with CSV `fields`). */
        GET_COMPACT,
        /** `POST /rest/api/3/search/jql` (`operationId: searchIssues`, JSON `body` with `List<String>` `fields`). */
        POST_BODY,
        /** `GET /rest/api/3/search/jql` (`operationId: searchAndReconsileIssuesUsingJql`, query params with `List<String>` `fields`). */
        GET_OFFICIAL,
        ;

        fun usesSearchOperation(): Boolean = this != GET_OFFICIAL
    }

    private fun runSearch(
        variant: SearchVariant,
        namespaceId: String,
        owner: String?,
        jql: String,
        limit: Int,
        fieldsCsv: String = JiraFields.CSV,
        fieldsList: List<String> = JiraFields.LIST,
        nextPageToken: String? = null,
    ): AppToolResult =
        when (variant) {
            SearchVariant.GET_COMPACT ->
                call(
                    namespaceId, owner, SEARCH,
                    buildMap {
                        put("jql", jql)
                        put("fields", fieldsCsv)
                        put("maxResults", limit)
                        nextPageToken?.let { put("nextPageToken", it) }
                    },
                )
            SearchVariant.POST_BODY ->
                call(
                    namespaceId, owner, SEARCH,
                    mapOf(
                        "body" to buildMap {
                            put("jql", jql)
                            put("fields", fieldsList)
                            put("maxResults", limit)
                            nextPageToken?.let { put("nextPageToken", it) }
                        },
                    ),
                )
            SearchVariant.GET_OFFICIAL ->
                call(
                    namespaceId, owner, RECONCILE_SEARCH,
                    buildMap {
                        put("jql", jql)
                        put("fields", fieldsList)
                        put("maxResults", limit)
                        nextPageToken?.let { put("nextPageToken", it) }
                    },
                )
        }

    override fun search(namespaceId: String, owner: String?, jql: String, maxResults: Int): JiraResult<ParsedSearch> {
        val wanted = maxResults.coerceIn(1, MAX_PAGE)
        val cacheKey = "$namespaceId|${integration()}"
        val remembered = searchVariants[cacheKey]
        val order = listOfNotNull(remembered) + SearchVariant.entries.filter { it != remembered }

        // First probe / page: start with up to `wanted` items, but automatically step down the page size and paginate
        // via `nextPageToken` when AgentOS's `maxResponseChars` (default 30_000 on uncurated integrations) cuts a large page!
        var pageSize = wanted
        var chosen = order.first()
        var firstResult = runSearch(chosen, namespaceId, owner, jql, pageSize)
        for (next in order.drop(1)) {
            if (firstResult.success) break
            val shouldTryNext = when {
                // The same operation in another shape is just as missing: only another operation is worth a call.
                firstResult.errorType == "TOOL_NOT_AVAILABLE" && next.usesSearchOperation() && chosen.usesSearchOperation() -> continue
                firstResult.errorType == "TOOL_NOT_AVAILABLE" -> true
                chosen == SearchVariant.GET_COMPACT && firstResult.errorType == "INVALID_INPUT" && "'body' is required" in (firstResult.errorMessage ?: firstResult.output) -> true
                chosen == SearchVariant.POST_BODY && firstResult.errorType == "INVALID_INPUT" -> true
                else -> false
            }
            if (!shouldTryNext) break
            chosen = next
            firstResult = runSearch(next, namespaceId, owner, jql, pageSize)
        }
        if (!firstResult.success) return firstResult.asFailure()
        searchVariants[cacheKey] = chosen

        // If the page was truncated by AgentOS (`[truncated: ...]`): shrink `pageSize` (down to 5, then without `description` and fetch descriptions individually!)
        while (TRUNCATION_MARKER in firstResult.output && pageSize > MIN_ADAPTIVE_PAGE) {
            pageSize = (pageSize / 2).coerceAtLeast(MIN_ADAPTIVE_PAGE)
            firstResult = runSearch(chosen, namespaceId, owner, jql, pageSize)
            if (!firstResult.success) return firstResult.asFailure()
        }

        var slimMode = false
        if (TRUNCATION_MARKER in firstResult.output) {
            // Even a small page with ADF descriptions exceeded maxResponseChars: search lightweight metadata first, then read descriptions per issue.
            slimMode = true
            pageSize = wanted.coerceAtMost(25)
            firstResult = runSearch(chosen, namespaceId, owner, jql, pageSize, fieldsCsv = SLIM_FIELDS_CSV, fieldsList = SLIM_FIELDS_LIST)
            if (!firstResult.success) return firstResult.asFailure()
            while (TRUNCATION_MARKER in firstResult.output && pageSize > 1) {
                pageSize = (pageSize / 2).coerceAtLeast(1)
                firstResult = runSearch(chosen, namespaceId, owner, jql, pageSize, fieldsCsv = SLIM_FIELDS_CSV, fieldsList = SLIM_FIELDS_LIST)
                if (!firstResult.success) return firstResult.asFailure()
            }
            truncated(firstResult, "search")?.let { return it }
        }

        val collected = mutableListOf<JiraIssue>()
        var currentResult = firstResult
        var recognisedAll = true
        var hasMore = false

        while (true) {
            val root = parseRoot(currentResult)
            val issuesNode = root?.get("issues")
            val pageIssues: List<JiraIssue>
            val nextToken: String?
            val isLast: Boolean
            if (root != null && issuesNode != null && issuesNode.isArray) {
                pageIssues = issuesNode.mapNotNull { json.issue(it) }
                nextToken = root.path("nextPageToken").asText("").takeIf { it.isNotBlank() }
                isLast = root.path("isLast").asBoolean(nextToken == null)
            } else {
                val fallback = json.search(currentResult)
                recognisedAll = recognisedAll && fallback.recognised
                pageIssues = fallback.issues
                nextToken = null
                isLast = !fallback.more
            }

            collected += if (slimMode) pageIssues.map { hydrateDescription(namespaceId, owner, it) } else pageIssues
            hasMore = !isLast || nextToken != null
            if (collected.size >= wanted || nextToken == null || isLast) break

            val remaining = (wanted - collected.size).coerceIn(1, pageSize)
            val nextCall = if (slimMode) {
                runSearch(chosen, namespaceId, owner, jql, remaining, fieldsCsv = SLIM_FIELDS_CSV, fieldsList = SLIM_FIELDS_LIST, nextPageToken = nextToken)
            } else {
                runSearch(chosen, namespaceId, owner, jql, remaining, nextPageToken = nextToken)
            }
            if (!nextCall.success) return nextCall.asFailure()
            if (TRUNCATION_MARKER in nextCall.output) {
                // Stop cleanly on the already collected complete pages and mark `more = true`, or fail if nothing was collected.
                if (collected.isNotEmpty()) {
                    hasMore = true
                    break
                }
                return truncated(nextCall, "search")!!
            }
            currentResult = nextCall
        }

        return JiraResult.Ok(ParsedSearch(collected.take(wanted), recognised = recognisedAll, more = hasMore || collected.size > wanted))
    }

    private fun hydrateDescription(namespaceId: String, owner: String?, issue: JiraIssue): JiraIssue {
        if (issue.description != null) return issue
        val res = call(namespaceId, owner, GET_ISSUE, mapOf("issueIdOrKey" to issue.key, "fields" to "summary,description"))
        if (!res.success || TRUNCATION_MARKER in res.output) return issue
        val parsed = parseRoot(res)?.let { json.issue(it) }
        return if (parsed?.description != null) issue.copy(description = parsed.description) else issue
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
        tools.call(namespaceId, owner, "${integration()}__$operationId", payload)

    private fun unit(result: AppToolResult): JiraResult<Unit> = if (result.success) JiraResult.Ok(Unit) else result.asFailure()

    /**
     * The object of the answer: its structured output, else its JSON text, else its YAML text (`HTTP_API` integrations in
     * AgentOS default to `responseFormat: yaml` when not explicitly set to `json`!). Null when truncated or unreadable.
     */
    private fun parseRoot(result: AppToolResult): JsonNode? {
        if (TRUNCATION_MARKER in result.output) return null
        strictRoot(result)?.let { return it }
        val text = result.output.trim().let { STATUS_LINE.find(it)?.let { m -> it.removeRange(m.range).trim() } ?: it }
        if (text.isEmpty()) return null
        return runCatching { yaml.readTree(text) }.getOrNull()?.takeIf { it.isObject }
    }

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
                "the answer to $what was cut by AgentOS: raise maxResponseChars of the ${integration()} integration or lower durable.jira.max-results",
            )
        } else {
            null
        }

    companion object {
        const val TRUNCATED = "TRUNCATED_ANSWER"
        const val UNREADABLE = "UNREADABLE_ANSWER"
        const val NO_ISSUE_KEY = "NO_ISSUE_KEY"
        private const val SEARCH = "searchIssues"
        private const val RECONCILE_SEARCH = "searchAndReconsileIssuesUsingJql"
        private const val GET_ISSUE = "getIssue"
        private const val GET_TRANSITIONS = "getTransitions"
        private const val DO_TRANSITION = "doTransition"
        private const val ADD_COMMENT = "addComment"
        private const val CREATE_ISSUE = "createIssue"
        private const val MAX_PAGE = 100
        private const val MIN_ADAPTIVE_PAGE = 5
        private val SLIM_FIELDS_LIST = JiraFields.LIST.filter { it != "description" }
        private val SLIM_FIELDS_CSV = SLIM_FIELDS_LIST.joinToString(",")
        private const val TRUNCATION_MARKER = "[truncated:"
        private val STATUS_LINE = Regex("^(Created|Accepted|No content)[ \\t]*\\r?\\n")
    }
}
