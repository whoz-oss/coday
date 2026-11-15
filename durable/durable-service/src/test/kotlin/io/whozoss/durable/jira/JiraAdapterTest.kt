package io.whozoss.durable.jira

import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.pipeline.Readiness
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeJira
import io.whozoss.durable.tracker.RestJiraApi
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JiraAdapterTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val properties = DurableProperties(jira = DurableProperties.Jira(siteUrl = "https://acme.atlassian.net"))

    private fun adapter(props: DurableProperties = properties, jira: FakeJira = FakeJira(), tools: FakeAppTools = FakeAppTools()) =
        JiraAdapter(props, jira, tools)

    private fun source(query: String = "filter = 10042", config: Map<String, Any?> = mapOf("onlyMine" to false)) =
        WatchSource(id = "s", kind = SourceKind.JIRA, title = "Customer bugs", query = query, config = config)

    private fun watch(source: WatchSource) = Watch(
        id = "w1", name = "CSM bugs", namespaceId = "ns", owner = "csm@example.com",
        sources = listOf(source), createdAt = now, updatedAt = now,
    )

    // ---------------------------------------------------------------------------------------------
    // inspect
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a pasted JQL becomes one source as written`() {
        val jira = FakeJira()
        val tools = FakeAppTools()
        val result = adapter(jira = jira, tools = tools).inspect("ns", "csm@example.com", "  project = CS AND type = Bug  ")

        val source = result.sources.single()
        assertEquals(SourceKind.JIRA, source.kind)
        assertEquals("project = CS AND type = Bug", source.query)
        assertEquals(false, source.config["onlyMine"])
        assertEquals(SourceKind.JIRA, result.origin.kind)
        assertTrue(tools.calls.isEmpty() && jira.calls.isEmpty())
    }

    @Test
    fun `a filter URL gives the saved filter, a URL with a JQL gives the decoded JQL`() {
        val adapter = adapter()

        val filter = adapter.inspect("ns", null, "https://acme.atlassian.net/jira/software/c/projects/CS/issues/?filter=10042")
        assertEquals("filter = 10042", filter.sources.single().query)
        assertEquals("filter-10042", filter.sources.single().id)
        assertEquals("acme.atlassian.net", filter.sources.single().config["site"])
        assertEquals("Jira filter 10042", filter.origin.title)

        val jql = adapter.inspect(
            "ns", null,
            "https://acme.atlassian.net/issues/?jql=project%20%3D%20CS%20AND%20labels%20%3D%20%22customer%22%20ORDER%20BY%20created%20DESC",
        )
        assertEquals("project = CS AND labels = \"customer\" ORDER BY created DESC", jql.sources.single().query)
    }

    @Test
    fun `a board URL scopes its filter JQL to the project and openSprints of the path, a board without filter is the open sprint of the project`() {
        val adapter = adapter()
        val board = "https://whoz.atlassian.net/jira/software/projects/WZ/boards/574"

        val mine = adapter.inspect(
            "ns", null,
            "$board?filter=assignee%20%3D%2063406aaa88ed2ebef97f1d4c&groupBy=custom",
        )
        assertEquals("project = WZ AND (assignee = 63406aaa88ed2ebef97f1d4c) AND sprint in openSprints()", mine.sources.single().query)
        assertEquals("whoz.atlassian.net", mine.sources.single().config["site"])
        assertEquals(SourceKind.JIRA, mine.origin.kind)

        // A JQL that already names a project and sprint is kept as is; a saved filter id still wins; no filter = the project's open sprint.
        assertEquals(
            "project = OTHER AND type = Bug AND sprint in openSprints()",
            adapter.inspect("ns", null, "$board?filter=project%20%3D%20OTHER%20AND%20type%20%3D%20Bug%20AND%20sprint%20in%20openSprints()").sources.single().query,
        )
        assertEquals("filter = 10042", adapter.inspect("ns", null, "$board?filter=10042").sources.single().query)
        assertEquals("project = WZ AND sprint in openSprints()", adapter.inspect("ns", null, board).sources.single().query)
        assertEquals(
            "project = WZ AND (assignee = me) AND sprint in openSprints() ORDER BY created DESC",
            adapter.inspect("ns", null, "$board?jql=assignee%20%3D%20me%20ORDER%20BY%20created%20DESC").sources.single().query,
        )
    }

    @Test
    fun `a dashboard URL is refused with a clear message when no tool reads dashboards`() {
        val tools = FakeAppTools()
        val e = assertFailsWith<IllegalArgumentException> {
            adapter(tools = tools).inspect("ns", null, "https://acme.atlassian.net/jira/dashboards/10100")
        }
        assertTrue("filter" in e.message!! && "JQL" in e.message!!)
        assertTrue(tools.calls.isEmpty())

        assertFailsWith<IllegalArgumentException> { adapter(tools = tools).inspect("ns", null, "https://acme.atlassian.net/jira/projects") }
    }

    @Test
    fun `a dashboard URL is read through the configured tool, its filters become sources`() {
        val withTool = DurableProperties(
            jira = DurableProperties.Jira(cloudId = "acme.atlassian.net", dashboardTool = "ATLASSIAN__getJiraDashboard"),
        )
        val tools = FakeAppTools { _, _ ->
            AppToolResult(true, """{"gadgets":[{"title":"Customer bugs","filterId":"10042"},{"title":"Unassigned","jql":"assignee is EMPTY"}]}""")
        }

        val result = adapter(withTool, tools = tools).inspect("ns", "csm@example.com", "https://acme.atlassian.net/jira/dashboards/10100")

        assertEquals(listOf("filter = 10042", "assignee is EMPTY"), result.sources.map { it.query })
        assertEquals("Customer bugs", result.sources.first().title)
        val (owner, tool, payload) = tools.calls.single()
        assertEquals("csm@example.com", owner)
        assertEquals("ATLASSIAN__getJiraDashboard", tool)
        assertEquals(mapOf("cloudId" to "acme.atlassian.net", "dashboardId" to "10100"), payload)

        val empty = FakeAppTools { _, _ -> AppToolResult(true, """{"gadgets":[]}""") }
        assertFailsWith<IllegalArgumentException> {
            adapter(withTool, tools = empty).inspect("ns", null, "https://acme.atlassian.net/jira/dashboards/10100")
        }
    }

    // ---------------------------------------------------------------------------------------------
    // gather
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a search gives one candidate per ticket with its fields, scrubbed`() {
        val jira = FakeJira().also { it.statuses["CS-12"] = "To Do" }
        val src = source()

        val page = adapter(jira = jira).gather(watch(src), src, now)

        val candidate = page.candidates.single()
        assertEquals("jira:CS-12", candidate.fingerprint)
        assertEquals("CS-12", candidate.externalKey)
        assertEquals("[CS-12] Export fails for CS-12", candidate.title)
        assertEquals(1, candidate.count)
        assertEquals(Instant.parse("2026-01-01T09:00:00Z"), candidate.firstSeen)
        assertEquals(Instant.parse("2026-01-01T09:30:00Z"), candidate.lastSeen)
        assertEquals(mapOf("status" to "To Do", "priority" to "High", "assignee" to "Jane"), candidate.attributes - Readiness.CONTENT_HASH)
        // The fingerprint of what a human edits to complete a ticket (summary + description), not Jira's `updated`.
        assertEquals(
            Readiness.contentHash("Export fails for CS-12", "Customer Acme cannot export, contact jane@acme.com"),
            candidate.attributes[Readiness.CONTENT_HASH],
        )
        val evidence = candidate.evidence.single().message
        assertTrue("<email>" in evidence && "jane@acme.com" !in evidence)
        assertEquals(SourceKind.JIRA, candidate.sourceKind)
        // A complete answer we understood: the sweep may compute which known tickets left the source.
        assertTrue(page.snapshot)
        assertFalse(page.truncated)
        assertNull(page.nextCursor)

        val call = jira.called("search").single()
        assertEquals("csm@example.com", call.owner)
        assertEquals("(filter = 10042) AND statusCategory != Done", call.args["jql"])
        assertEquals(50, call.args["maxResults"])
    }

    @Test
    fun `a search answer without dates gets now as dates`() {
        val tools = FakeAppTools { _, _ -> AppToolResult(true, """{"issues":[{"key":"CS-3","fields":{"summary":"S"}}],"isLast":true}""") }
        val src = source()

        val candidate = JiraAdapter(properties, RestJiraApi(properties.jira, tools), tools)
            .gather(watch(src), src, now).candidates.single()

        assertEquals("CS-3", candidate.externalKey)
        assertTrue(candidate.evidence.isEmpty())
        assertEquals(now, candidate.firstSeen)
        assertEquals(now, candidate.lastSeen)
    }

    @Test
    fun `onlyMine adds the assignee clause, an ORDER BY stays last`() {
        assertEquals(
            "(project = CS) AND assignee = currentUser() AND statusCategory != Done",
            JiraAdapter.effectiveJql(source("project = CS", mapOf("onlyMine" to true))),
        )
        assertEquals(
            "(project = CS) AND statusCategory != Done ORDER BY created DESC",
            JiraAdapter.effectiveJql(source("project = CS ORDER BY created DESC")),
        )
        assertEquals(
            "(project = CS) AND assignee = currentUser() AND statusCategory != Done",
            JiraAdapter.effectiveJql(source("project = CS", mapOf("onlyMine" to "true"))),
        )

        val jira = FakeJira()
        val mine = source("project = CS", mapOf("onlyMine" to true))
        adapter(jira = jira).gather(watch(mine), mine, now)
        assertTrue("assignee = currentUser()" in jira.called("search").single().args["jql"] as String)
    }

    @Test
    fun `a full page is truncated and not a snapshot, a failing Jira fails the gather with its reason`() {
        val one = DurableProperties(jira = DurableProperties.Jira(maxResults = 1))
        val jira = FakeJira().also { it.statuses["CS-1"] = "To Do"; it.statuses["CS-2"] = "To Do" }
        val src = source()
        val page = adapter(one, jira).gather(watch(src), src, now)
        assertTrue(page.truncated)
        assertFalse(page.snapshot)
        assertEquals(1, page.candidates.size)
        assertEquals(1, jira.called("search").single().args["maxResults"])

        val refused = FakeAppTools { _, _ -> AppToolResult(false, "", errorType = "AUTHORIZATION_REQUIRED", errorMessage = "authorize JIRA") }
        val failing = JiraAdapter(properties, RestJiraApi(properties.jira, refused), refused)
        val e = assertFailsWith<IllegalStateException> { failing.gather(watch(src), src, now) }
        assertTrue("AUTHORIZATION_REQUIRED" in e.message!! && "authorize JIRA" in e.message!!)
    }

    // ---------------------------------------------------------------------------------------------
    // link
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `the ticket link uses the configured site, else the site of the pasted URL, else a cloud id host`() {
        val candidate = Candidate("jira:CS-12", "s", count = 1, firstSeen = now, lastSeen = now, externalKey = "CS-12")
        val pasted = source(config = mapOf("onlyMine" to false, "site" to "other.atlassian.net"))

        // Configured site wins, with or without scheme and trailing slash.
        assertEquals("https://acme.atlassian.net/browse/CS-12", adapter().link(pasted, candidate))
        val bare = DurableProperties(jira = DurableProperties.Jira(siteUrl = "acme.atlassian.net/"))
        assertEquals("https://acme.atlassian.net/browse/CS-12", adapter(bare).link(source(), candidate))

        // No configured site: the one of the pasted URL.
        val none = DurableProperties()
        assertEquals("https://other.atlassian.net/browse/CS-12", adapter(none).link(pasted, candidate))
        assertNull(adapter(none).link(source(), candidate))
        assertNull(adapter(none).link(pasted, Candidate("f", "s", count = 1, firstSeen = now, lastSeen = now)))

        // mcp mode: a cloud id that is a host still gives a link.
        val mcp = DurableProperties(jira = DurableProperties.Jira(mode = "mcp", cloudId = "mcp.atlassian.net"))
        assertEquals("https://mcp.atlassian.net/browse/CS-12", adapter(mcp).link(source(), candidate))
    }
}
