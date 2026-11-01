package io.whozoss.durable.tracker

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.DashboardTarget
import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JiraTicketsTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")

    private class RecordingTools(val answers: MutableList<AppToolResult>) : AppTools {
        val calls = mutableListOf<Triple<String?, String, Map<String, Any?>>>()

        override fun call(namespaceId: String, owner: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
            calls += Triple(owner, toolName, payload)
            return answers.removeAt(0)
        }
    }

    private val watch = Watch(
        id = "w1", name = "Prod API", namespaceId = "ns", owner = "owner@example.com",
        dashboard = DashboardTarget("abc-def-ghi", "API errors"),
        actions = WatchActions(jiraProjectKey = "BUG"),
        createdAt = now, updatedAt = now,
    )
    private val incident = Incident(
        id = "i1", watchId = "w1", fingerprint = "0123456789abcdef0123", service = "api", errorType = "NullPointerException",
        pattern = "Order failed", sourceId = "1", firstSeen = now, lastSeen = now, reopenCount = 1, createdAt = now, updatedAt = now,
    )
    private val properties = DurableProperties(jira = DurableProperties.Jira(cloudId = "acme.atlassian.net"))

    private fun ok(text: String) = AppToolResult(true, text)

    @Test
    fun `searches the occurrence label first, then creates the ticket with the brief`() {
        val created = jacksonObjectMapper().readTree("""{"key":"BUG-77","id":"10001"}""")
        val tools = RecordingTools(mutableListOf(ok("""{"issues":[]}"""), AppToolResult(true, "created", created)))

        val outcome = JiraTickets(properties, tools).ensureTicket(watch, incident)

        assertEquals("BUG-77", outcome.key)
        val (owner, searchTool, search) = tools.calls[0]
        assertEquals("owner@example.com", owner)
        assertEquals("ATLASSIAN__searchJiraIssuesUsingJql", searchTool)
        assertEquals("project = \"BUG\" AND labels = \"durable-0123456789abcdef-1\" ORDER BY created DESC", search["jql"])
        val (_, createTool, payload) = tools.calls[1]
        assertEquals("ATLASSIAN__createJiraIssue", createTool)
        assertEquals("acme.atlassian.net", payload["cloudId"])
        assertEquals("BUG", payload["projectKey"])
        assertEquals("Bug", payload["issueTypeName"])
        assertEquals("[coday-durable] NullPointerException in api", payload["summary"])
        assertTrue("Fingerprint: 0123456789abcdef0123" in payload["description"] as String)
        assertEquals(mapOf("labels" to listOf("coday-durable", "durable-0123456789abcdef-1")), payload["additional_fields"])
    }

    @Test
    fun `a ticket already carrying the label is reused, nothing is created`() {
        val tools = RecordingTools(mutableListOf(ok("""{"issues":[{"key":"BUG-12","fields":{"summary":"x"}}]}""")))

        val outcome = JiraTickets(properties, tools).ensureTicket(watch, incident)

        assertEquals(TicketOutcome("BUG-12", reused = true), outcome)
        assertEquals(1, tools.calls.size)
    }

    @Test
    fun `failures come back as reasons, never as a guessed key`() {
        val unauthorized = AppToolResult(false, "", errorType = "AUTHORIZATION_REQUIRED", errorMessage = "authorize integration 'ATLASSIAN'")
        val refused = JiraTickets(properties, RecordingTools(mutableListOf(unauthorized))).ensureTicket(watch, incident)
        assertNull(refused.key)
        assertTrue("AUTHORIZATION_REQUIRED" in refused.error!!)

        val noKey = JiraTickets(properties, RecordingTools(mutableListOf(ok("[]"), ok("done, OTHER-3")))).ensureTicket(watch, incident)
        assertNull(noKey.key)
        assertTrue("without a BUG issue key" in noKey.error!!)

        val noCloud = JiraTickets(DurableProperties(), RecordingTools(mutableListOf())).ensureTicket(watch, incident)
        assertEquals("DURABLE_JIRA_CLOUD_ID is not set", noCloud.error)
    }
}
