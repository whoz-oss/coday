package io.whozoss.durable.github

import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.datadog.DatadogLogsAdapter
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.jira.JiraAdapter
import io.whozoss.durable.pipeline.SourceAdapters
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeDatadog
import io.whozoss.durable.support.FakeJira
import io.whozoss.durable.support.GithubSweepFixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a pasted address is: detection, inspect of a repository / search / workflow URL, clear refusals, no host is ever fetched. */
class GithubDetectionAndInspectTest {
    private val f = GithubSweepFixture()
    private val all = SourceAdapters(
        listOf(
            // Registered in an arbitrary order on purpose: detection follows the priority, then the kind order.
            JiraAdapter(DurableProperties(), FakeJira(), FakeAppTools()),
            f.adaptersFor(f.properties).require(SourceKind.GITHUB_ACTIONS),
            DatadogLogsAdapter(FakeDatadog(), DurableProperties()),
            f.adaptersFor(f.properties).require(SourceKind.GITHUB_ISSUES),
        ),
    )

    private fun kindOf(input: String) = all.detect(input)?.kind

    @Test
    fun `repository issues, search and Actions addresses are told apart, and win over the Jira path rules`() {
        listOf(
            "https://github.com/acme/app/issues",
            "https://github.com/acme/app/issues?q=is%3Aissue+is%3Aopen+label%3Abug",
            "https://github.com/issues?q=repo%3Aacme%2Fapp+is%3Aopen",
            "https://github.com/search?q=repo%3Aacme%2Fapp+label%3Abug&type=issues",
            "https://github.com/acme/app label:bug is:open",
            "repo:acme/app is:issue is:open label:bug",
            "  https://www.github.com/acme/app/issues?q=label%3Abug  ",
        ).forEach { assertEquals(SourceKind.GITHUB_ISSUES, kindOf(it), it) }
        listOf(
            "https://github.com/acme/app/actions",
            "https://github.com/acme/app/actions/workflows/ci.yml",
            "https://github.com/acme/app/actions/workflows/ci.yml?query=branch%3Amain",
            "actions repo:acme/app workflow:ci.yml branch:main",
        ).forEach { assertEquals(SourceKind.GITHUB_ACTIONS, kindOf(it), it) }
    }

    @Test
    fun `Jira and Datadog addresses are still detected as before`() {
        assertEquals(SourceKind.JIRA, kindOf("https://acme.atlassian.net/issues/?filter=10042"))
        assertEquals(SourceKind.JIRA, kindOf("project = PROJ AND type = Bug"))
        assertEquals(SourceKind.JIRA, kindOf("https://jira.example.com/browse/CS-12"))
        assertEquals(SourceKind.DATADOG_LOGS, kindOf("https://app.datadoghq.eu/dashboard/abc-def-ghi/x"))
        assertEquals(SourceKind.DATADOG_LOGS, kindOf("abc-def-ghi"))
        assertNull(kindOf("https://example.com/some/page"))
        assertNull(kindOf("hello world"))
    }

    @Test
    fun `every GitHub example is recognised by its own adapter`() {
        listOf(SourceKind.GITHUB_ISSUES, SourceKind.GITHUB_ACTIONS).forEach { kind ->
            val adapter = all.require(kind)
            assertTrue(adapter.examples.isNotEmpty())
            adapter.examples.forEach { assertEquals(kind, all.detect(it)?.kind, it) }
        }
    }

    @Test
    fun `inspect of an issues URL gives one scoped, issue-only search source in JSON or YAML and reads GitHub as the owner`() {
        val yamlTools = FakeAppTools { _, _ ->
            AppToolResult(
                true,
                """
                total_count: 5
                incomplete_results: false
                items:
                  - number: 1655
                    title: Implement /btw
                    state: open
                    html_url: https://github.com/whoz-oss/coday/issues/1655
                """.trimIndent(),
            )
        }
        val yamlAdapter = GithubIssuesAdapter(f.properties, GithubClient(f.properties, yamlTools), f.incidents)
        val yamlResult = yamlAdapter.inspect("ns", "alice@example.com", "https://github.com/whoz-oss/coday/issues?q=is%3Aopen")
        assertEquals("GitHub issues (5 match now)", yamlResult.origin.title)
        assertEquals("repo:whoz-oss/coday is:open is:issue no:assignee", yamlResult.sources.single().query)

        f.github.issues += f.github.issue(1)

        val result = all.require(SourceKind.GITHUB_ISSUES).inspect(
            "ns", "alice@example.com", "https://github.com/acme/app/issues?q=is%3Aissue+is%3Aopen+label%3Abug",
        )

        val source = result.sources.single()
        assertEquals(SourceKind.GITHUB_ISSUES, source.kind)
        assertEquals("repo:acme/app is:issue is:open label:bug no:assignee", source.query)
        assertEquals(SourceKind.GITHUB_ISSUES, result.origin.kind)
        val probe = f.github.called("searchIssues").single()
        assertEquals("alice@example.com", probe.first)
        assertEquals("repo:acme/app is:issue is:open label:bug no:assignee", probe.third["q"])
        assertEquals(1, probe.third["per_page"])
    }

    @Test
    fun `a repository URL followed by a search, a search URL and a bare search are taken, is issue, is open and no assignee are added`() {
        val issues = all.require(SourceKind.GITHUB_ISSUES)

        assertEquals(
            "repo:acme/app label:bug is:open is:issue no:assignee",
            issues.inspect("ns", null, "https://github.com/acme/app label:bug is:open").sources.single().query,
        )
        assertEquals(
            "repo:acme/app is:open is:issue no:assignee",
            issues.inspect("ns", null, "https://github.com/acme/app/issues").sources.single().query,
        )
        assertEquals(
            "repo:acme/app is:open is:issue no:assignee",
            issues.inspect("ns", null, "https://github.com/issues?q=repo%3Aacme%2Fapp+is%3Aopen").sources.single().query,
        )
        // A closed state asked for explicitly is kept.
        assertEquals(
            "repo:acme/app is:closed is:issue no:assignee",
            issues.inspect("ns", null, "repo:acme/app is:closed").sources.single().query,
        )
    }

    @Test
    fun `only the unassigned issues are searched unless the search itself talks about assignees`() {
        val effective = { raw: String -> GithubIssuesAdapter.effectiveQuery(raw) }

        assertEquals("repo:acme/app is:issue is:open no:assignee", effective("repo:acme/app"))
        // Already asked for, in any form: left as the user wrote it (is:issue and is:open are still added).
        assertEquals("repo:acme/app assignee:bob is:issue is:open", effective("repo:acme/app assignee:bob"))
        assertEquals("repo:acme/app -assignee:bob is:issue is:open", effective("repo:acme/app -assignee:bob"))
        assertEquals("repo:acme/app no:assignee is:issue is:open", effective("repo:acme/app no:assignee"))
        assertEquals("repo:acme/app ASSIGNEE:bob is:issue is:open", effective("repo:acme/app ASSIGNEE:bob"))
        // A word that merely contains it is not the qualifier.
        assertEquals("repo:acme/app label:assignee is:issue is:open no:assignee", effective("repo:acme/app label:assignee"))
        // Idempotent: the stored query is read again at every sweep.
        assertEquals(effective("repo:acme/app label:bug"), effective(effective("repo:acme/app label:bug")))
    }

    @Test
    fun `a search that could pull pull requests or all of GitHub is refused`() {
        val issues = all.require(SourceKind.GITHUB_ISSUES)

        val pr = assertFailsWith<IllegalArgumentException> { issues.inspect("ns", null, "repo:acme/app is:pr is:open") }
        assertTrue("Pull requests are not watched" in pr.message!!, pr.message)
        val unscoped = assertFailsWith<IllegalArgumentException> { issues.inspect("ns", null, "https://github.com/issues?q=label%3Abug") }
        assertTrue("must be scoped" in unscoped.message!!, unscoped.message)
        assertTrue(f.github.calls.isEmpty(), "a refused address reads nothing: ${f.github.calls}")
    }

    @Test
    fun `inspect of an Actions URL keeps the workflow and the branch, and lists the filters it ignores`() {
        f.github.runs += f.github.run(1)
        val actions = all.require(SourceKind.GITHUB_ACTIONS)

        val result = actions.inspect(
            "ns", "alice@example.com",
            "https://github.com/acme/app/actions/workflows/ci.yml?query=branch%3Amain+event%3Apush+is%3Afailure",
        )

        val source = result.sources.single()
        assertEquals("acme/app", source.config["repo"])
        assertEquals("ci.yml", source.config["workflow"])
        assertEquals("main", source.config["branch"])
        assertEquals("push", source.config["event"])
        assertTrue(result.ignored.single().startsWith("is:failure"), result.ignored.toString())
        val probe = f.github.called("listWorkflowRunsForWorkflow").single()
        assertEquals("ci.yml", probe.third["workflow_id"])
        assertEquals("main", probe.third["branch"])

        val text = actions.inspect("ns", null, "actions repo:acme/app branch:release").sources.single()
        assertEquals("release", text.config["branch"])
        assertEquals("", text.config["workflow"])
    }

    @Test
    fun `unsupported GitHub pages are refused with the reason, not guessed`() {
        val issues = all.require(SourceKind.GITHUB_ISSUES)
        val actions = all.require(SourceKind.GITHUB_ACTIONS)

        fun message(block: () -> Unit) = assertFailsWith<IllegalArgumentException> { block() }.message!!

        assertTrue("does not say what to watch" in message { issues.inspect("ns", null, "https://github.com/acme/app") })
        assertTrue("single issue" in message { issues.inspect("ns", null, "https://github.com/acme/app/issues/12") })
        assertTrue("pull requests are not watched" in message { issues.inspect("ns", null, "https://github.com/acme/app/pull/12") })
        assertTrue("pull requests are not watched" in message { issues.inspect("ns", null, "https://github.com/pulls") })
        assertTrue("type=issues" in message { issues.inspect("ns", null, "https://github.com/search?q=repo%3Aacme%2Fapp&type=code") })
        assertTrue("not a repository address" in message { issues.inspect("ns", null, "https://github.com/settings/profile") })
        assertTrue("Actions address" in message { issues.inspect("ns", null, "https://github.com/acme/app/actions") })

        assertTrue("single workflow run" in message { actions.inspect("ns", null, "https://github.com/acme/app/actions/runs/123") })
        assertTrue("not an Actions page" in message { actions.inspect("ns", null, "https://github.com/acme/app/issues?q=x") })
        assertTrue("not an Actions page" in message { actions.inspect("ns", null, "https://github.com/acme/app") })
        assertTrue("repo:owner/name" in message { actions.inspect("ns", null, "actions workflow:ci.yml") })
        assertTrue(f.github.calls.isEmpty(), "refused addresses read nothing: ${f.github.calls}")
    }

    @Test
    fun `a host that is not GitHub is refused and never fetched, an Enterprise host is opt-in`() {
        val issues = all.require(SourceKind.GITHUB_ISSUES)
        val actions = all.require(SourceKind.GITHUB_ACTIONS)

        val foreign = assertFailsWith<IllegalArgumentException> { issues.inspect("ns", null, "https://evil.example/acme/app/issues?q=label%3Abug") }
        assertTrue("evil.example" in foreign.message!! && "never fetches another host" in foreign.message!!, foreign.message)
        assertFailsWith<IllegalArgumentException> { actions.inspect("ns", null, "https://169.254.169.254/acme/app/actions") }
        assertTrue(f.github.calls.isEmpty())
        assertNull(all.detect("https://evil.example/acme/app/actions")?.takeIf { it.kind == SourceKind.GITHUB_ACTIONS })

        val ghe = DurableProperties(github = DurableProperties.Github(webHosts = "github.com, git.acme.io"))
        val adapter = f.adaptersFor(ghe).require(SourceKind.GITHUB_ISSUES)
        assertEquals("repo:acme/app is:open is:issue no:assignee", adapter.inspect("ns", null, "https://git.acme.io/acme/app/issues").sources.single().query)
    }

    @Test
    fun `a missing integration, grant or token fails the inspect with what to do, never an empty success`() {
        f.github.failEvery = AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE", errorMessage = "No tool GITHUB_API__searchIssues")
        val missing = assertFailsWith<GithubApiException> {
            all.require(SourceKind.GITHUB_ISSUES).inspect("ns", "alice@example.com", "repo:acme/app label:bug")
        }
        assertTrue("GITHUB_API is not installed" in missing.message!! && "agentos.apps.registrations" in missing.message!!, missing.message)

        f.github.failEvery = AppToolResult(false, "", errorType = "AUTHORIZATION_REQUIRED", errorMessage = "No usable credential")
        val token = assertFailsWith<GithubApiException> {
            all.require(SourceKind.GITHUB_ACTIONS).inspect("ns", "alice@example.com", "https://github.com/acme/app/actions")
        }
        assertTrue("GITHUB_TOKEN" in token.message!!, token.message)
        assertTrue("Bearer" !in token.message!!)

        f.github.failEvery = null
        f.github.failOperation["listWorkflowRuns"] = AppToolResult(false, "HTTP 404: Not Found", errorType = "HTTP_CLIENT_ERROR", errorMessage = "HTTP 404: Not Found")
        val notFound = assertFailsWith<GithubApiException> {
            all.require(SourceKind.GITHUB_ACTIONS).inspect("ns", null, "https://github.com/acme/nope/actions")
        }
        assertTrue(notFound.notFound && "cannot read it" in notFound.message!!, notFound.message)
    }
}
