package io.whozoss.durable.tracker

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeJira
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JiraTicketsTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val mapper = jacksonObjectMapper()

    private val watch = Watch(
        id = "w1", name = "Prod API", namespaceId = "ns", owner = "owner@example.com",
        origin = WatchOrigin(SourceKind.DATADOG_LOGS, "abc-def-ghi", "API errors"),
        actions = WatchActions(jiraProjectKey = "BUG"),
        createdAt = now, updatedAt = now,
    )
    private val incident = WorkItem(
        id = "i1", watchId = "w1", fingerprint = "0123456789abcdef0123", service = "api", errorType = "NullPointerException",
        pattern = "Order failed", sourceId = "1", firstSeen = now, lastSeen = now, reopenCount = 1, createdAt = now, updatedAt = now,
    )
    private val properties = DurableProperties()

    private fun ok(text: String) = AppToolResult(true, text)

    /** Answers of a scripted AgentOS, in call order. */
    private fun scripted(vararg answers: AppToolResult): FakeAppTools {
        val queue = answers.toMutableList()
        return FakeAppTools { _, _ -> queue.removeAt(0) }
    }

    @Test
    fun `searches the occurrence label first, then creates the ticket with the brief`() {
        val jira = FakeJira()

        val outcome = JiraTickets(properties, jira).ensureTicket(watch, incident)

        assertEquals("BUG-1", outcome.key)
        val search = jira.called("search").single()
        assertEquals("owner@example.com", search.owner)
        assertEquals("project = \"BUG\" AND labels = \"durable-0123456789abcdef-1\" ORDER BY created DESC", search.args["jql"])
        assertEquals(1, search.args["maxResults"])
        val create = jira.called("create").single()
        assertEquals("BUG", create.args["project"])
        assertEquals("Bug", create.args["issueType"])
        assertEquals("[coday-durable] NullPointerException in api", create.args["summary"])
        assertEquals(listOf("coday-durable", "durable-0123456789abcdef-1"), create.args["labels"])
    }

    @Test
    fun `a ticket already carrying the label is reused, nothing is created`() {
        val tools = scripted(ok("""{"issues":[{"id":"1","key":"BUG-12","fields":{"summary":"x"}}],"isLast":true}"""))

        val outcome = JiraTickets(properties, RestJiraApi(properties.jira, tools)).ensureTicket(watch, incident)

        assertEquals(TicketOutcome("BUG-12", reused = true), outcome)
        assertEquals(1, tools.calls.size)
    }

    @Test
    fun `through REST the ticket is created with an ADF description and its key read from the 201`() {
        val tools = scripted(ok("""{"issues":[],"isLast":true}"""), ok("Created\n{\"id\":\"10001\",\"key\":\"BUG-77\",\"self\":\"https://acme.atlassian.net/rest/api/3/issue/10001\"}"))

        val outcome = JiraTickets(properties, RestJiraApi(properties.jira, tools)).ensureTicket(watch, incident)

        assertEquals(TicketOutcome("BUG-77"), outcome)
        val (owner, tool, payload) = tools.calls[1]
        assertEquals("owner@example.com", owner)
        assertEquals("JIRA__createIssue", tool)
        assertEquals(setOf("body"), payload.keys)
        val fields = (payload["body"] as Map<*, *>)["fields"] as Map<*, *>
        assertEquals(mapOf("key" to "BUG"), fields["project"])
        assertEquals(mapOf("name" to "Bug"), fields["issuetype"])
        assertEquals("[coday-durable] NullPointerException in api", fields["summary"])
        assertEquals(listOf("coday-durable", "durable-0123456789abcdef-1"), fields["labels"])
        val description = mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(fields["description"])
        assertEquals("doc", description["type"].asText())
        assertTrue("Fingerprint: 0123456789abcdef0123" in description.toString())
        assertEquals("paragraph", description["content"].first()["type"].asText())
    }

    @Test
    fun `failures come back as reasons, never as a guessed key`() {
        val unauthorized = AppToolResult(false, "", errorType = "AUTHORIZATION_REQUIRED", errorMessage = "authorize integration 'JIRA'")
        val refused = JiraTickets(properties, RestJiraApi(properties.jira, scripted(unauthorized))).ensureTicket(watch, incident)
        assertNull(refused.key)
        assertTrue("AUTHORIZATION_REQUIRED" in refused.error!!)

        val noKey = JiraTickets(properties, RestJiraApi(properties.jira, scripted(ok("""{"issues":[]}"""), ok("done, OTHER-3"))))
            .ensureTicket(watch, incident)
        assertNull(noKey.key)
        assertTrue("without a BUG issue key" in noKey.error!!)

        val noProject = JiraTickets(properties, FakeJira()).ensureTicket(watch.copy(actions = WatchActions()), incident)
        assertEquals("no Jira project configured on the watch", noProject.error)
    }

    @Test
    fun `in mcp mode the tickets are searched and created with the Atlassian tools, and the cloud id is required`() {
        val mcp = DurableProperties(jira = DurableProperties.Jira(mode = "mcp", cloudId = "acme.atlassian.net"))
        val created = mapper.readTree("""{"key":"BUG-9","id":"1"}""")
        val answers = mutableListOf(ok("""{"issues":[]}"""), AppToolResult(true, "created", created))
        val tools = FakeAppTools { _, _ -> answers.removeAt(0) }

        val outcome = JiraTickets(mcp, McpJiraApi(mcp.jira, tools)).ensureTicket(watch, incident)

        assertEquals("BUG-9", outcome.key)
        val (_, searchTool, search) = tools.calls[0]
        assertEquals("ATLASSIAN__searchJiraIssuesUsingJql", searchTool)
        assertEquals("acme.atlassian.net", search["cloudId"])
        val (_, createTool, payload) = tools.calls[1]
        assertEquals("ATLASSIAN__createJiraIssue", createTool)
        assertEquals("BUG", payload["projectKey"])
        assertEquals("Bug", payload["issueType"])
        assertEquals(listOf("coday-durable", "durable-0123456789abcdef-1"), payload["labels"])

        val noCloud = DurableProperties(jira = DurableProperties.Jira(mode = "mcp"))
        val outcomeWithoutCloud = JiraTickets(noCloud, McpJiraApi(noCloud.jira, FakeAppTools())).ensureTicket(watch, incident)
        assertTrue("DURABLE_JIRA_CLOUD_ID is not set" in outcomeWithoutCloud.error!!)
    }
}
