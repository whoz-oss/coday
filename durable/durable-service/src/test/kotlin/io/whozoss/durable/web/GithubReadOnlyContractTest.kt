package io.whozoss.durable.web

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import io.whozoss.durable.domain.SourceKind
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pins the preparatory, READ-ONLY GitHub HTTP_API integration (`agentos-config/integrations/GITHUB_API.yaml`, its compact
 * spec and the grant template): the spec and the integration config agree on the operations, nothing can write, the
 * GitHub headers and the pagination bounds are right, and the skill does not claim a durable GitHub source.
 * Reads the real files, no Spring context.
 */
class GithubReadOnlyContractTest {
    private val expectedOperations = setOf(
        "searchIssues", "listRepoIssues", "getIssue", "listIssueComments", "getRepository",
        "listWorkflowRuns", "listWorkflowRunsForWorkflow", "getWorkflowRun", "listWorkflowRunJobs", "getWorkflowJob",
        "listPullRequests", "getPullRequest", "listCheckRunsForRef",
    )
    private val pullRequestAndChecks = setOf("listPullRequests", "getPullRequest", "listCheckRunsForRef")

    private val yaml = YAMLMapper()

    private fun repoFile(relative: String): File {
        // Gradle runs tests from the module directory (durable/durable-service).
        val candidates = listOf(File(relative), File("..").resolve(relative), File("../..").resolve(relative))
        return candidates.firstOrNull { it.exists() } ?: error("$relative not found from ${File(".").absoluteFile}")
    }

    private fun spec(): JsonNode = yaml.readTree(repoFile("agentos-config/specs/github-readonly.yaml"))
    private fun integration(): JsonNode = yaml.readTree(repoFile("agentos-config/integrations/GITHUB_API.yaml"))
    private fun template(): JsonNode = yaml.readTree(repoFile("agentos-config/agents/GithubRead.template.yaml"))

    /** (method, path, operation node) of every operation of the spec. */
    private fun operations(): List<Triple<String, String, JsonNode>> = buildList {
        spec().path("paths").fields().forEach { (path, item) ->
            item.fields().forEach { (method, op) -> add(Triple(method, path, op)) }
        }
    }

    private fun byId(id: String) = operations().single { it.third.path("operationId").asText() == id }

    /** Parameters of an operation, local `#/components/parameters/x` references resolved. */
    private fun parameters(op: JsonNode): List<JsonNode> = op.path("parameters").map { p ->
        p.path("\$ref").asText("").takeIf { it.isNotEmpty() }
            ?.let { spec().path("components").path("parameters").path(it.substringAfterLast('/')) }
            ?: p
    }

    @Test
    fun `the spec is an OpenAPI 3 document of api github com with exactly the expected read operations`() {
        val spec = spec()
        assertTrue(spec.path("openapi").asText().startsWith("3."))
        assertEquals("https://api.github.com", spec.path("servers").path(0).path("url").asText())
        val ids = operations().map { it.third.path("operationId").asText() }
        assertEquals(ids.size, ids.toSet().size, "duplicate operationId")
        assertEquals(expectedOperations, ids.toSet())
    }

    @Test
    fun `nothing in the spec can write, rerun, cancel or dispatch`() {
        operations().forEach { (method, path, op) ->
            assertEquals("get", method, "$method $path is not a read")
            assertFalse(op.has("requestBody"), "$path declares a request body")
        }
        val forbidden = Regex("(rerun|cancel|dispatch|create|delete|update|merge|approve|comment$)", RegexOption.IGNORE_CASE)
        operations().forEach { (_, path, op) ->
            assertTrue(!forbidden.containsMatchIn(op.path("operationId").asText()), "operation of $path looks like a write")
        }
    }

    @Test
    fun `the GitHub REST paths are the documented ones`() {
        val expected = mapOf(
            "searchIssues" to "/search/issues",
            "getRepository" to "/repos/{owner}/{repo}",
            "listRepoIssues" to "/repos/{owner}/{repo}/issues",
            "getIssue" to "/repos/{owner}/{repo}/issues/{issue_number}",
            "listIssueComments" to "/repos/{owner}/{repo}/issues/{issue_number}/comments",
            "listWorkflowRuns" to "/repos/{owner}/{repo}/actions/runs",
            "listWorkflowRunsForWorkflow" to "/repos/{owner}/{repo}/actions/workflows/{workflow_id}/runs",
            "getWorkflowRun" to "/repos/{owner}/{repo}/actions/runs/{run_id}",
            "listWorkflowRunJobs" to "/repos/{owner}/{repo}/actions/runs/{run_id}/jobs",
            "getWorkflowJob" to "/repos/{owner}/{repo}/actions/jobs/{job_id}",
            "listPullRequests" to "/repos/{owner}/{repo}/pulls",
            "getPullRequest" to "/repos/{owner}/{repo}/pulls/{pull_number}",
            "listCheckRunsForRef" to "/repos/{owner}/{repo}/commits/{ref}/check-runs",
        )
        expected.forEach { (id, path) -> assertEquals(path, byId(id).second, id) }
    }

    @Test
    fun `every path placeholder is declared as a required path parameter`() {
        operations().forEach { (_, path, op) ->
            val placeholders = Regex("\\{([^}]+)}").findAll(path).map { it.groupValues[1] }.toSet()
            val declared = parameters(op).filter { it.path("in").asText() == "path" }
            assertEquals(placeholders, declared.map { it.path("name").asText() }.toSet(), path)
            declared.forEach { assertTrue(it.path("required").asBoolean(false), "${it.path("name").asText()} of $path") }
        }
    }

    @Test
    fun `pagination is bounded to 100 per page with an explicit page, on every list`() {
        val lists = operations().filter { (_, _, op) -> parameters(op).any { it.path("name").asText() == "per_page" } }
        // Every list has both parameters; the single reads (get*) have none.
        assertEquals(
            setOf(
                "searchIssues", "listRepoIssues", "listIssueComments", "listWorkflowRuns", "listWorkflowRunsForWorkflow",
                "listWorkflowRunJobs", "listPullRequests", "listCheckRunsForRef",
            ),
            lists.map { it.third.path("operationId").asText() }.toSet(),
        )
        lists.forEach { (_, path, op) ->
            val params = parameters(op)
            val perPage = params.single { it.path("name").asText() == "per_page" }.path("schema")
            assertEquals(100, perPage.path("maximum").asInt(), "per_page maximum of $path")
            assertEquals(1, perPage.path("minimum").asInt(), "per_page minimum of $path")
            assertTrue(params.any { it.path("name").asText() == "page" }, "page of $path")
        }
    }

    @Test
    fun `the issue tools warn that lists include pull requests and that search is capped at 1000`() {
        val search = byId("searchIssues").third
        val description = search.path("description").asText()
        assertTrue("is:issue" in description, "searchIssues must tell to use is:issue")
        assertTrue("1000" in description, "searchIssues must state the 1000 results cap")
        assertTrue(parameters(search).single { it.path("name").asText() == "q" }.path("required").asBoolean(false))
        val list = byId("listRepoIssues").third.path("description").asText()
        assertTrue("pull request" in list.lowercase() && "searchIssues" in list, "listRepoIssues must warn about PRs")
    }

    @Test
    fun `the integration is a read-only HTTP_API named GITHUB_API on the existing GITHUB_TOKEN`() {
        val integration = integration()
        val name = integration.path("name").asText()
        assertEquals("GITHUB_API", name)
        // Plugin naming limits: [A-Za-z0-9_-]+, no "__", at most 56 characters; and every tool name stays within 64.
        assertTrue(Regex("[A-Za-z0-9_-]+").matches(name) && "__" !in name && name.length <= 56)
        assertTrue(expectedOperations.all { "${name}__$it".length <= 64 })
        assertEquals("HTTP_API", integration.path("integrationType").asText())
        assertEquals("GITHUB_TOKEN", integration.path("authSettingName").asText())
        // It must not shadow the existing GITHUB integration (gh CLI through BASH).
        assertTrue(name != "GITHUB")
        val parameters = integration.path("parameters")
        assertEquals(false, parameters.path("allowMutations").asBoolean(true), "allowMutations must be explicitly false")
        assertEquals("{{NAMESPACE_CONFIG_PATH}}/specs/github-readonly.yaml", parameters.path("spec").path("file").asText())
        assertEquals("https://api.github.com", parameters.path("baseUrl").asText())
        assertTrue(parameters.path("maxTools").isMissingNode || parameters.path("maxTools").asInt() >= expectedOperations.size)
    }

    @Test
    fun `the GitHub headers are pinned and no credential header is configured`() {
        val headers = integration().path("parameters").path("defaultHeaders")
        assertEquals("application/vnd.github+json", headers.path("Accept").asText())
        assertEquals("2022-11-28", headers.path("X-GitHub-Api-Version").asText())
        val reserved = setOf("authorization", "proxy-authorization", "cookie", "host")
        assertTrue(headers.fieldNames().asSequence().none { it.lowercase() in reserved })
        // The agent never sets them: the spec declares no header parameter.
        assertTrue(operations().none { parameters(it.third).any { p -> p.path("in").asText() == "header" } })
    }

    @Test
    fun `every per-operation override of the integration names an operation of the spec and keeps something`() {
        val overrides = integration().path("parameters").path("operations")
        val ids = overrides.map { it.path("operationId").asText() }
        assertEquals(ids.size, ids.toSet().size, "duplicate override")
        assertTrue(expectedOperations.containsAll(ids), "override of an unknown operation: ${ids - expectedOperations}")
        overrides.forEach { assertTrue(it.path("keepPaths").size() > 0, "${it.path("operationId").asText()} keeps nothing") }
        // GitHub answers carry dozens of *_url fields: every operation of the spec is trimmed.
        assertEquals(expectedOperations, ids.toSet())
    }

    @Test
    fun `the grant template is additive, grants only operations of the spec and never touches the execution mode`() {
        val template = template()
        // Only the integrations map: no name, no executionMode, no instructions, nothing that overwrites an agent.
        assertEquals(setOf("integrations"), template.fieldNames().asSequence().toSet())
        assertEquals(setOf("GITHUB_API"), template.path("integrations").fieldNames().asSequence().toSet())
        val tools = template.path("integrations").path("GITHUB_API").map { it.asText() }
        assertEquals(tools.size, tools.toSet().size)
        // The PR / checks tools are opt-in (commented out) and everything granted exists in the spec.
        assertEquals(expectedOperations - pullRequestAndChecks, tools.toSet())
        assertTrue(!repoFile("agentos-config/agents/GithubRead.template.yaml").readText().contains("executionMode:\\s*\\w".toRegex()),
            "the template must not set an executionMode")
    }

    @Test
    fun `the skill separates a point-in-time GitHub read from the durable GitHub watches and states what is refused`() {
        val skill = repoFile("agentos-config/skills/coday-pilotage/SKILL.md").readText()
        assertTrue("GITHUB_API__searchIssues" in skill)
        assertTrue("point-in-time" in skill)
        // The two durable kinds exist and the skill says so, with what they never do.
        assertTrue(SourceKind.entries.any { it == SourceKind.GITHUB_ISSUES } && SourceKind.entries.any { it == SourceKind.GITHUB_ACTIONS })
        assertTrue("GITHUB_ISSUES" in skill && "GITHUB_ACTIONS" in skill)
        assertTrue("ALERT" in skill && "never" in skill.lowercase())
        // The stale claim of the preparatory slice is gone.
        assertFalse("NOT supported yet" in skill)
        assertFalse("has no GitHub source" in skill)
    }

    @Test
    fun `the integration is the one the watches read, every operation they call exists in the spec and stays trimmed with its keepPaths`() {
        val used = setOf(
            "searchIssues", "getIssue", "listIssueComments", "listWorkflowRuns", "listWorkflowRunsForWorkflow", "getWorkflowRun", "listWorkflowRunJobs",
        )
        assertTrue(expectedOperations.containsAll(used))
        val overrides = integration().path("parameters").path("operations").associateBy { it.path("operationId").asText() }
        fun keeps(op: String) = overrides.getValue(op).path("keepPaths").map { it.asText() }.toSet()
        // What the issue watches need to identify, date and label an issue (a keepPaths without them would make the sweep fail loudly).
        assertTrue(keeps("searchIssues").containsAll(setOf("items.*.number", "items.*.repository_url", "items.*.html_url", "items.*.updated_at", "items.*.labels.*.name", "items.*.comments", "items.*.pull_request.html_url", "total_count", "incomplete_results")))
        assertTrue("body" in keeps("getIssue") && "body" in keeps("listIssueComments"))
        // What the Actions watches need: identity, status, conclusion, attempt, link, and the jobs and steps of a failed run.
        val runKeys = setOf("workflow_runs.*.id", "workflow_runs.*.status", "workflow_runs.*.conclusion", "workflow_runs.*.run_attempt", "workflow_runs.*.html_url", "workflow_runs.*.head_branch", "total_count")
        assertTrue(keeps("listWorkflowRuns").containsAll(runKeys))
        assertTrue(keeps("listWorkflowRunsForWorkflow").containsAll(runKeys))
        assertTrue(keeps("getWorkflowRun").containsAll(setOf("id", "status", "conclusion", "run_attempt", "html_url")))
        assertTrue(keeps("listWorkflowRunJobs").containsAll(setOf("jobs.*.name", "jobs.*.conclusion", "jobs.*.steps.*.name", "jobs.*.steps.*.conclusion")))
        // The two operations that carry free text have their own, larger cap.
        assertTrue(overrides.getValue("getIssue").path("maxResponseChars").asInt() > 30000)
        assertTrue(overrides.getValue("listIssueComments").path("maxResponseChars").asInt() > 30000)
    }

    @Test
    fun `the coday-durable app is granted the seven reads of the watches and nothing that writes`() {
        val yaml = repoFile("../agentos/agentos-service/src/main/resources/application.yml").readText()
        val durable = yaml.substringAfter("- name: coday-durable").substringBefore("- name: factory")
        val granted = Regex("AGENTOS_APP_CODAY_DURABLE_GITHUB:GITHUB_API}__(\\w+)").findAll(durable).map { it.groupValues[1] }.toSet()
        assertEquals(
            setOf("searchIssues", "getIssue", "listIssueComments", "listWorkflowRuns", "listWorkflowRunsForWorkflow", "getWorkflowRun", "listWorkflowRunJobs"),
            granted,
        )
        assertTrue(expectedOperations.containsAll(granted))
        // No wildcard on GitHub: a future write operation of the integration would not be granted by accident.
        assertFalse("GITHUB_API}__*" in durable)
    }
}
