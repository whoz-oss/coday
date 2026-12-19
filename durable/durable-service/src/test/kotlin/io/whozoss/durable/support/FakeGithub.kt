package io.whozoss.durable.support

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools

/**
 * A tiny stateful GitHub behind the AgentOS app tool call (`GITHUB__<operationId>`), the shape of the answers being the ones of
 * the integration after its `keepPaths`. Every call is recorded as (owner, operation, payload). Paginates like GitHub (`per_page`,
 * `page`), so truncation and quotas can be tested; a run or an issue absent from the state answers 404.
 */
class FakeGithub(private val integration: String = "GITHUB") : AppTools {
    private val mapper = ObjectMapper()
    val calls = mutableListOf<Triple<String?, String, Map<String, Any?>>>()

    /** Issues and pull requests of the search, newest first (a pull request has a `pull_request` key). */
    val issues = mutableListOf<ObjectNode>()
    val bodies = mutableMapOf<Int, String>()
    val comments = mutableMapOf<Int, List<Pair<String, String>>>()

    /** Runs of the list, newest first. */
    val runs = mutableListOf<ObjectNode>()
    val jobs = mutableMapOf<Long, List<ObjectNode>>()

    /** Pull requests by number (the answer of getPullRequest), their reviews and commits. */
    val pulls = mutableMapOf<Int, ObjectNode>()
    val reviews = mutableMapOf<Int, List<ObjectNode>>()
    val commits = mutableMapOf<Int, List<ObjectNode>>()

    /** Set: every call fails with this result (a missing integration, a refused token, GitHub down...). */
    var failEvery: AppToolResult? = null

    /** Set: the calls of these operations fail with this result. */
    val failOperation = mutableMapOf<String, AppToolResult>()

    /** Set: the operations whose answer is cut by maxResponseChars. */
    val truncated = mutableSetOf<String>()
    var incompleteResults = false

    fun called(operation: String) = calls.filter { it.second == operation }

    fun issue(
        number: Int,
        title: String = "Export fails $number",
        labels: List<String> = listOf("bug"),
        updatedAt: String = "2026-01-01T09:30:00Z",
        commentCount: Int = 0,
        body: String = "Click Export on the Orders page: HTTP 500 since 2026-01-01, tenant acme",
        repo: String = "acme/app",
        pullRequest: Boolean = false,
        state: String = "open",
    ): ObjectNode {
        val node = mapper.createObjectNode()
        node.put("number", number).put("title", title).put("state", state)
        node.put("html_url", "https://github.com/$repo/${if (pullRequest) "pull" else "issues"}/$number")
        node.put("repository_url", "https://api.github.com/repos/$repo")
        node.putObject("user").put("login", "jane")
        node.putArray("labels").also { a -> labels.forEach { a.addObject().put("name", it) } }
        node.putArray("assignees")
        node.put("comments", commentCount).put("created_at", "2026-01-01T09:00:00Z").put("updated_at", updatedAt)
        if (pullRequest) node.putObject("pull_request").put("html_url", "https://github.com/$repo/pull/$number")
        bodies[number] = body
        return node
    }

    fun run(
        id: Long,
        status: String = "completed",
        conclusion: String? = "success",
        attempt: Int = 1,
        name: String = "CI",
        branch: String = "main",
        repo: String = "acme/app",
        number: Int = id.toInt(),
    ): ObjectNode {
        val node = mapper.createObjectNode()
        node.put("id", id).put("name", name).put("display_title", "Fix export").put("run_number", number).put("run_attempt", attempt)
        node.put("event", "push").put("status", status)
        if (conclusion == null) node.putNull("conclusion") else node.put("conclusion", conclusion)
        node.put("head_branch", branch).put("head_sha", "abcdef1234567")
        node.put("html_url", "https://github.com/$repo/actions/runs/$id")
        node.put("created_at", "2026-01-01T09:00:00Z").put("updated_at", "2026-01-01T09:10:00Z")
        node.putObject("actor").put("login", "jane")
        return node
    }

    fun job(name: String, conclusion: String, failedStep: String? = null): ObjectNode {
        val node = mapper.createObjectNode()
        node.put("id", name.hashCode().toLong()).put("name", name).put("status", "completed").put("conclusion", conclusion)
        val steps = node.putArray("steps")
        steps.addObject().put("number", 1).put("name", "Set up job").put("status", "completed").put("conclusion", "success")
        failedStep?.let { steps.addObject().put("number", 2).put("name", it).put("status", "completed").put("conclusion", "failure") }
        return node
    }

    /** Replaces a run of the list (a status change, a rerun). */
    fun replaceRun(node: ObjectNode) {
        val id = node.path("id").asLong()
        val index = runs.indexOfFirst { it.path("id").asLong() == id }
        if (index >= 0) runs[index] = node else runs.add(0, node)
    }

    override fun call(namespaceId: String, owner: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
        val operation = toolName.removePrefix("${integration}__")
        calls += Triple(owner, operation, payload)
        failEvery?.let { return it }
        failOperation[operation]?.let { return it }
        if (operation in truncated) return AppToolResult(true, "{\"items\":[{\"number\":1... [truncated: showing 30000 of 91000 chars; narrow with keepPaths or paginate]")
        return when (operation) {
            "searchIssues" -> {
                val page = pageOf(issues, payload)
                ok(mapper.createObjectNode().also {
                    it.put("total_count", issues.size).put("incomplete_results", incompleteResults)
                    it.putArray("items").addAll(page)
                })
            }
            "getIssue" -> {
                val number = (payload["issue_number"] as Number).toInt()
                val node = issues.firstOrNull { it.path("number").asInt() == number } ?: return notFound()
                ok(node.deepCopy().also { it.put("body", bodies[number].orEmpty()) })
            }
            "listIssueComments" -> {
                val number = (payload["issue_number"] as Number).toInt()
                val all = comments[number].orEmpty().map { (login, body) ->
                    mapper.createObjectNode().also { it.putObject("user").put("login", login); it.put("body", body) } as ObjectNode
                }
                ok(mapper.createArrayNode().addAll(pageOf(all, payload)))
            }
            "listWorkflowRuns", "listWorkflowRunsForWorkflow" -> {
                val branch = payload["branch"] as? String
                val workflow = payload["workflow_id"] as? String
                val matching = runs.filter {
                    (branch == null || it.path("head_branch").asText() == branch) &&
                        (workflow == null || it.path("name").asText().equals(workflow.removeSuffix(".yml"), ignoreCase = true))
                }
                ok(mapper.createObjectNode().also {
                    it.put("total_count", matching.size)
                    it.putArray("workflow_runs").addAll(pageOf(matching, payload))
                })
            }
            "getWorkflowRun" -> {
                val id = (payload["run_id"] as Number).toLong()
                ok(runs.firstOrNull { it.path("id").asLong() == id } ?: return notFound())
            }
            "listWorkflowRunJobs" -> {
                val id = (payload["run_id"] as Number).toLong()
                ok(mapper.createObjectNode().also {
                    val list = jobs[id].orEmpty()
                    it.put("total_count", list.size)
                    it.putArray("jobs").addAll(list)
                })
            }
            "getPullRequest" -> ok(pulls[(payload["pull_number"] as Number).toInt()] ?: return notFound())
            "listPullRequestReviews" -> ok(mapper.createArrayNode().addAll(pageOf(reviews[(payload["pull_number"] as Number).toInt()].orEmpty(), payload)))
            "listPullRequestCommits" -> ok(mapper.createArrayNode().addAll(pageOf(commits[(payload["pull_number"] as Number).toInt()].orEmpty(), payload)))
            else -> AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE", errorMessage = "no tool $toolName")
        }
    }

    private fun pageOf(all: List<ObjectNode>, payload: Map<String, Any?>): List<JsonNode> {
        val perPage = (payload["per_page"] as? Number)?.toInt() ?: 30
        val page = (payload["page"] as? Number)?.toInt() ?: 1
        return all.drop((page - 1) * perPage).take(perPage)
    }

    private fun ok(node: JsonNode) = AppToolResult(true, mapper.writeValueAsString(node))

    private fun notFound() = AppToolResult(false, "HTTP 404: Not Found", errorType = "HTTP_CLIENT_ERROR", errorMessage = "HTTP 404: Not Found")
}
