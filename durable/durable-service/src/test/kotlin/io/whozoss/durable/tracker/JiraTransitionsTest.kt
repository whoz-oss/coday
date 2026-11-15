package io.whozoss.durable.tracker

import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.support.FakeAppTools
import io.whozoss.durable.support.FakeJira
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JiraTransitionsTest {
    private val now = Instant.parse("2026-01-01T10:00:00Z")
    private val properties = DurableProperties()
    private val watch = Watch(id = "w1", name = "CSM bugs", namespaceId = "ns", owner = "csm@example.com", createdAt = now, updatedAt = now)

    private fun item(status: String?, kind: SourceKind = SourceKind.JIRA, key: String? = "CS-1") = WorkItem(
        id = "i1", watchId = "w1", fingerprint = "jira:CS-1", sourceKind = kind, jiraKey = key,
        attributes = status?.let { mapOf("status" to it) } ?: emptyMap(),
        firstSeen = now, lastSeen = now, createdAt = now, updatedAt = now,
    )

    private fun jira(status: String = "To Do") = FakeJira().also { it.statuses["CS-1"] = status }

    @Test
    fun `a transition is chosen by its name, whatever the case, and applied with its id`() {
        val jira = jira()

        val outcome = JiraTickets(properties, jira).transition(watch, item("To Do"), "START PROGRESS")

        assertEquals("In Progress", outcome.ref)
        assertNull(outcome.error)
        assertEquals("In Progress", jira.statuses["CS-1"])
        val call = jira.called("transition").single()
        assertEquals("csm@example.com", call.owner)
        assertEquals(mapOf("issueKey" to "CS-1", "transitionId" to "11"), call.args)
    }

    @Test
    fun `a transition is chosen by the status it leads to`() {
        val jira = jira("In Progress")

        val outcome = JiraTickets(properties, jira).transition(watch, item("In Progress"), "technical review")

        assertEquals("Technical Review", outcome.ref)
        assertEquals("Technical Review", jira.statuses["CS-1"])
        assertEquals("21", jira.called("transition").single().args["transitionId"])
    }

    @Test
    fun `a ticket already in the target status is settled without any call`() {
        val jira = jira("In Progress")

        val outcome = JiraTickets(properties, jira).transition(watch, item("In Progress"), "in progress")

        assertEquals("already In Progress", outcome.ref)
        assertTrue(jira.calls.isEmpty())
    }

    @Test
    fun `an item that is not a Jira ticket reads its status first`() {
        val jira = jira("In Progress")

        val already = JiraTickets(properties, jira).transition(watch, item(null, SourceKind.DATADOG_LOGS), "In Progress")

        assertEquals("already In Progress", already.ref)
        assertEquals(listOf("issueStatus"), jira.calls.map { it.op })
    }

    @Test
    fun `a missing transition is an explicit error listing the available ones, nothing is applied`() {
        val jira = jira()

        val outcome = JiraTickets(properties, jira).transition(watch, item("To Do"), "Deployed")

        assertNull(outcome.ref)
        val error = outcome.error!!
        assertTrue("CS-1" in error && "Deployed" in error)
        assertTrue("Start progress → In Progress" in error && "Send to review → Technical Review" in error, error)
        assertTrue(jira.called("transition").isEmpty())
        assertEquals("To Do", jira.statuses["CS-1"])
    }

    @Test
    fun `a refused Jira and a missing ticket come back as reasons`() {
        val refused = FakeAppTools { _, _ -> AppToolResult(false, "", errorType = "AUTHORIZATION_REQUIRED", errorMessage = "authorize JIRA") }
        val outcome = JiraTickets(properties, RestJiraApi(properties.jira, refused)).transition(watch, item("To Do"), "In Progress")
        assertNull(outcome.ref)
        assertTrue("AUTHORIZATION_REQUIRED" in outcome.error!! && "authorize JIRA" in outcome.error!!)

        assertEquals("no Jira ticket yet", JiraTickets(properties, jira()).transition(watch, item("To Do", key = null), "x").error)
    }
}
