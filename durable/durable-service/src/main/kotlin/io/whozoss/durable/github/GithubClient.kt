package io.whozoss.durable.github

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import io.whozoss.durable.agentos.AgentOsAppTools
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import org.springframework.stereotype.Component

/**
 * A GitHub read that failed, with what to do about it. [notFound]: GitHub answered 404 (a deleted run, an unknown workflow, a
 * repository the token cannot read). Always fails the inspect or the sweep: it is never an empty success. Only the AgentOS error
 * type and message are carried: no token passes through coday-durable.
 */
class GithubApiException(val errorType: String?, message: String, val notFound: Boolean = false) : IllegalStateException(message)

/**
 * The GitHub REST API through the AgentOS `HTTP_API` integration `GITHUB_API` (read-only, spec in
 * `agentos-config/specs/github-readonly.yaml`): `POST /api/apps/tool-calls` as the watch owner, tool `<integration>__<operationId>`,
 * payload = the path / query parameters by name. coday-durable itself stores no GitHub token, but GitHub is NOT called without one: AgentOS sends
 * the `GITHUB_TOKEN` Auth Setting of the watch owner (an external credential the installer must provide) as `Authorization: Bearer`.
 *
 * | Method | Tool | Payload |
 * |---|---|---|
 * | [searchIssues] | `searchIssues` | `{q, sort: updated, order: desc, per_page, page}` → `{total_count, incomplete_results, items}` |
 * | [issue] | `getIssue` | `{owner, repo, issue_number}` → the issue with its `body` (the search does not carry it) |
 * | [issueComments] | `listIssueComments` | `{owner, repo, issue_number, per_page, page}` → `[comment]` |
 * | [workflowRuns] | `listWorkflowRuns` / `listWorkflowRunsForWorkflow` | `{owner, repo, [workflow_id], branch, event, actor, per_page, page}` → `{total_count, workflow_runs}` |
 * | [workflowRun] | `getWorkflowRun` | `{owner, repo, run_id}` |
 * | [runJobs] | `listWorkflowRunJobs` | `{owner, repo, run_id, filter: latest, per_page}` → `{total_count, jobs}` |
 * | [pullRequest] | `getPullRequest` | `{owner, repo, pull_number}` |
 * | [pullRequestReviews] | `listPullRequestReviews` | `{owner, repo, pull_number, per_page, page}` → `[review]` |
 * | [pullRequestCommits] | `listPullRequestCommits` | `{owner, repo, pull_number, per_page, page}` → `[commit]` |
 *
 * An answer cut by the integration's `maxResponseChars` is refused with [TRUNCATED] (never guessed at). The response envelope is
 * read strictly: a list operation must carry its array, else [UNREADABLE].
 */
@Component
class GithubClient(
    private val properties: DurableProperties,
    private val tools: AppTools,
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) {
    private fun integration() = settings.current().githubIntegration.ifBlank { properties.github.integrationName }
    private val mapper = ObjectMapper()
    private val yaml = YAMLMapper()

    data class IssuePage(val items: List<JsonNode>, val total: Int, val incomplete: Boolean)

    data class RunPage(val runs: List<JsonNode>, val total: Int)

    fun searchIssues(namespaceId: String, user: String?, q: String, perPage: Int, page: Int): IssuePage {
        val action = "search issues (page $page)"
        val node = call(
            namespaceId, user, "searchIssues", action,
            mapOf("q" to q, "sort" to "updated", "order" to "desc", "per_page" to perPage.coerceIn(1, MAX_PAGE), "page" to page),
        )
        return IssuePage(
            items = list(node, "items", action),
            total = node.path("total_count").asInt(0),
            incomplete = node.path("incomplete_results").asBoolean(false),
        )
    }

    fun issue(namespaceId: String, user: String?, owner: String, repo: String, number: Int): JsonNode =
        call(
            namespaceId, user, "getIssue", "read the issue $owner/$repo#$number",
            mapOf("owner" to owner, "repo" to repo, "issue_number" to number),
        )

    fun issueComments(namespaceId: String, user: String?, owner: String, repo: String, number: Int, perPage: Int, page: Int): List<JsonNode> {
        val action = "read the comments of $owner/$repo#$number"
        val node = call(
            namespaceId, user, "listIssueComments", action,
            mapOf("owner" to owner, "repo" to repo, "issue_number" to number, "per_page" to perPage.coerceIn(1, MAX_PAGE), "page" to page.coerceAtLeast(1)),
        )
        return list(node, "", action)
    }

    @Suppress("LongParameterList")
    fun workflowRuns(
        namespaceId: String,
        user: String?,
        owner: String,
        repo: String,
        workflow: String?,
        branch: String?,
        event: String?,
        actor: String?,
        perPage: Int,
        page: Int,
    ): RunPage {
        val action = "list the workflow runs of $owner/$repo (page $page)"
        val payload = buildMap<String, Any?> {
            put("owner", owner)
            put("repo", repo)
            workflow?.let { put("workflow_id", it) }
            branch?.let { put("branch", it) }
            event?.let { put("event", it) }
            actor?.let { put("actor", it) }
            put("per_page", perPage.coerceIn(1, MAX_PAGE))
            put("page", page)
        }
        val node = call(namespaceId, user, if (workflow != null) "listWorkflowRunsForWorkflow" else "listWorkflowRuns", action, payload)
        return RunPage(list(node, "workflow_runs", action), node.path("total_count").asInt(0))
    }

    fun workflowRun(namespaceId: String, user: String?, owner: String, repo: String, runId: Long): JsonNode =
        call(
            namespaceId, user, "getWorkflowRun", "read the run $runId of $owner/$repo",
            mapOf("owner" to owner, "repo" to repo, "run_id" to runId),
        )

    fun runJobs(namespaceId: String, user: String?, owner: String, repo: String, runId: Long): List<JsonNode> {
        val action = "read the jobs of the run $runId of $owner/$repo"
        val node = call(
            namespaceId, user, "listWorkflowRunJobs", action,
            mapOf("owner" to owner, "repo" to repo, "run_id" to runId, "filter" to "latest", "per_page" to MAX_PAGE),
        )
        return list(node, "jobs", action)
    }

    /** One pull request (state, merged, merged_at, closed_at, author, commits count). Activity records only. */
    fun pullRequest(namespaceId: String, user: String?, owner: String, repo: String, number: Int): JsonNode =
        call(
            namespaceId, user, "getPullRequest", "read the pull request $owner/$repo#$number",
            mapOf("owner" to owner, "repo" to repo, "pull_number" to number),
        )

    /** The submitted reviews of a pull request, first page of [MAX_PAGE] (activity records: rounds, first review date). */
    fun pullRequestReviews(namespaceId: String, user: String?, owner: String, repo: String, number: Int): List<JsonNode> {
        val action = "read the reviews of $owner/$repo#$number"
        val node = call(
            namespaceId, user, "listPullRequestReviews", action,
            mapOf("owner" to owner, "repo" to repo, "pull_number" to number, "per_page" to MAX_PAGE, "page" to 1),
        )
        return list(node, "", action)
    }

    /** The commits of a pull request, first page of [MAX_PAGE] (activity records: commits a human added after the agent). */
    fun pullRequestCommits(namespaceId: String, user: String?, owner: String, repo: String, number: Int): List<JsonNode> {
        val action = "read the commits of $owner/$repo#$number"
        val node = call(
            namespaceId, user, "listPullRequestCommits", action,
            mapOf("owner" to owner, "repo" to repo, "pull_number" to number, "per_page" to MAX_PAGE, "page" to 1),
        )
        return list(node, "", action)
    }

    private fun call(namespaceId: String, user: String?, operationId: String, action: String, payload: Map<String, Any?>): JsonNode {
        val result = tools.call(namespaceId, user, "${integration()}__$operationId", payload)
        if (!result.success) {
            val detail = detailOf(result)
            throw GithubApiException(result.errorType, describe(action, result.errorType, detail), notFound = NOT_FOUND.containsMatchIn(detail))
        }
        result.structuredOutput?.takeIf { it.isObject || it.isArray }?.let { return it }
        val text = result.output.trim()
        if (TRUNCATION_MARKER in text) {
            throw GithubApiException(
                TRUNCATED,
                "GitHub: the answer to $action was cut by AgentOS: raise maxResponseChars of $operationId in the ${integration()} integration " +
                    "(agentos-config/integrations/GITHUB_API.yaml) or lower durable.github.max-issues / max-runs",
            )
        }
        val node = parseTree(text)
        return node ?: throw GithubApiException(UNREADABLE, "GitHub: unreadable answer to $action: ${text.take(120)}")
    }

    /**
     * Reads JSON first, then YAML (`HTTP_API` integrations in AgentOS default to `responseFormat: yaml` when not set to `json`,
     * which renders `total_count: 5\nitems:\n  - number: 1655...`). Only an object or an array is accepted.
     */
    private fun parseTree(text: String): JsonNode? {
        if (text.isEmpty()) return null
        if (text.startsWith("{") || text.startsWith("[")) {
            runCatching { mapper.readTree(text) }.getOrNull()?.takeIf { it.isObject || it.isArray }?.let { return it }
        }
        return runCatching { yaml.readTree(text) }.getOrNull()?.takeIf { it.isObject || it.isArray }
    }

    private fun list(node: JsonNode, field: String, action: String): List<JsonNode> {
        val items = if (field.isEmpty()) node else node.path(field)
        if (!items.isArray) throw GithubApiException(UNREADABLE, "GitHub: unexpected answer to $action: no '${field.ifEmpty { "list" }}' array")
        return items.toList()
    }

    private fun detailOf(result: AppToolResult): String =
        (result.errorMessage ?: result.output.takeIf { it.isNotBlank() })?.take(300) ?: "no detail"

    /** One actionable line: what failed, AgentOS' error type and message, and what to check. */
    private fun describe(action: String, type: String?, detail: String): String {
        val hint = when {
            type == "TOOL_NOT_AVAILABLE" ->
                "the integration ${integration()} is not installed in this namespace, or the coday-durable app is not granted its tools " +
                    "(agentos.apps.registrations)"
            type == "AUTHORIZATION_REQUIRED" || type == "AUTH_MISSING" || type == "UNAUTHORIZED" ->
                "the GITHUB_TOKEN Auth Setting is missing or refused for the watch owner: it must be a GitHub token allowed to read this repository"
            type == "FORBIDDEN" -> "GitHub refused: permission of the token, or its rate limit"
            type == AgentOsAppTools.UNREACHABLE -> "AgentOS is unreachable"
            NOT_FOUND.containsMatchIn(detail) -> "not found, or the GITHUB_TOKEN of the watch owner cannot read it"
            else -> null
        }
        return "GitHub: could not $action${type?.let { " ($it)" }.orEmpty()}: $detail" + (hint?.let { " — $it" }.orEmpty())
    }

    companion object {
        const val TRUNCATED = "TRUNCATED_ANSWER"
        const val UNREADABLE = "UNREADABLE_ANSWER"
        const val MAX_PAGE = 100
        private const val TRUNCATION_MARKER = "[truncated:"
        private val NOT_FOUND = Regex("\\b404\\b")
    }
}
