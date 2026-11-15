package io.whozoss.durable.tracker

import io.whozoss.durable.agentos.AgentOsAppTools
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.support.FakeAppTools
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** [McpJiraApi] against the payloads and answers of the live Atlassian MCP server (Rovo). */
class McpJiraApiTest {
    private val properties = DurableProperties(jira = DurableProperties.Jira(mode = "mcp", cloudId = "4db2a805-1111"))

    private fun api(tools: FakeAppTools, props: DurableProperties = properties) = McpJiraApi(props.jira, tools)

    private fun answering(output: String) = FakeAppTools { _, _ -> AppToolResult(true, output) }

    @Suppress("UNCHECKED_CAST")
    private fun <T> JiraResult<T>.ok(): T = (assertIs<JiraResult.Ok<*>>(this) as JiraResult.Ok<T>).value

    private val realSearchAnswer =
        """{"data":{"nextPageToken":"Ck11cGRh","isLast":false,"appliedContentFormat":"mixed","issues":[""" +
            """{"id":"125527","key":"WZ-35838","fields":{"summary":"[AgentLoop] FE - Display unread conversation warning in Astra homepage",""" +
            """"status":{"name":"Prêt","statusCategory":{"name":"A faire"}},"assignee":{"displayName":"Benjamin VALDES"},""" +
            """"priority":{"name":"Medium"},"created":"2026-10-28T14:06:18.773+0100","updated":"2026-11-07T09:44:21.623+0100"}},""" +
            """{"id":"124052","key":"WZ-35421","fields":{"summary":"[Factory] cycle de vie git/github d'un ticket ",""" +
            """"status":{"name":"Brouillon","statusCategory":{"name":"A faire"}},"assignee":{"displayName":"Benjamin VALDES"},""" +
            """"priority":{"name":"High"},"created":"2026-10-12T15:57:40.685+0200","updated":"2026-11-07T09:44:12.358+0100"}}]}}"""

    @Test
    fun `search reads the real answer and sees there is more inside the data envelope`() {
        val tools = answering(realSearchAnswer)

        val parsed = api(tools).search("ns", "owner@example.com", "project = WZ", 2).ok()

        val (owner, tool, payload) = tools.calls.single()
        assertEquals("owner@example.com", owner)
        assertEquals("ATLASSIAN__searchJiraIssuesUsingJql", tool)
        assertEquals(
            mapOf("cloudId" to "4db2a805-1111", "jql" to "project = WZ", "fields" to JiraFields.LIST, "maxResults" to 2),
            payload,
        )

        assertTrue(parsed.recognised)
        assertTrue(parsed.more, "isLast=false inside data: there is more")
        assertEquals(listOf("WZ-35838", "WZ-35421"), parsed.issues.map { it.key })
        val first = parsed.issues.first()
        assertEquals("[AgentLoop] FE - Display unread conversation warning in Astra homepage", first.summary)
        assertEquals("Prêt", first.status)
        assertEquals("Medium", first.priority)
        assertEquals("Benjamin VALDES", first.assignee)
        assertEquals(Instant.parse("2026-10-28T13:06:18.773Z"), first.created)
        assertEquals(Instant.parse("2026-11-07T08:44:21.623Z"), first.updated)
        assertEquals(Instant.parse("2026-10-12T13:57:40.685Z"), parsed.issues[1].created)
    }

    @Test
    fun `a last page inside the data envelope is complete`() {
        val last = answering("""{"data":{"isLast":true,"issues":[{"id":"1","key":"WZ-1","fields":{"summary":"a"}}]}}""")

        val parsed = api(last).search("ns", null, "x", 10).ok()

        assertTrue(parsed.recognised)
        assertFalse(parsed.more)
        assertEquals("WZ-1", parsed.issues.single().key)
    }

    @Test
    fun `a ticket is created with the verified keys only, its key read from the answer`() {
        val tools = answering("""{"data":{"id":"1","key":"WZ-1"}}""")

        val key = api(tools).create("ns", "owner@example.com", "WZ", "Bug", "A title", "Body\n\n```\nstack\n```", listOf("coday-durable", "durable-x-0")).ok()

        assertEquals("WZ-1", key)
        val (_, tool, payload) = tools.calls.single()
        assertEquals("ATLASSIAN__createJiraIssue", tool)
        assertEquals(setOf("cloudId", "projectKey", "summary", "issueType", "description", "contentFormat", "labels"), payload.keys)
        assertFalse("issueTypeName" in payload)
        assertFalse("additional_fields" in payload)
        assertEquals("4db2a805-1111", payload["cloudId"])
        assertEquals("WZ", payload["projectKey"])
        assertEquals("Bug", payload["issueType"])
        assertEquals("A title", payload["summary"])
        assertEquals("Body\n\n```\nstack\n```", payload["description"])
        assertEquals("markdown", payload["contentFormat"])
        assertEquals(listOf("coday-durable", "durable-x-0"), payload["labels"])
    }

    @Test
    fun `the transitions come from getJiraIssue with expand transitions`() {
        val tools = answering("""{"data":{"key":"WZ-1","transitions":[{"id":"31","name":"Start","to":{"name":"In Progress"}}]}}""")

        val transitions = api(tools).transitions("ns", "owner@example.com", "WZ-1").ok()

        assertEquals(listOf(JiraTransition("31", "Start", "In Progress")), transitions)
        val (_, tool, payload) = tools.calls.single()
        assertEquals("ATLASSIAN__getJiraIssue", tool)
        assertEquals(
            mapOf("cloudId" to "4db2a805-1111", "issueIdOrKey" to "WZ-1", "fields" to listOf("status"), "expand" to "transitions"),
            payload,
        )
    }

    @Test
    fun `an answer without transitions is an explicit failure`() {
        val failure = assertIs<JiraResult.Failure>(api(answering("""{"data":{"key":"WZ-1"}}""")).transitions("ns", null, "WZ-1"))

        assertEquals(RestJiraApi.UNREADABLE, failure.type)
    }

    @Test
    fun `the status of a ticket is read through the data envelope`() {
        val tools = answering("""{"data":{"key":"WZ-1","fields":{"status":{"name":"Prêt"}}}}""")

        assertEquals("Prêt", api(tools).issueStatus("ns", null, "WZ-1").ok())

        val (_, tool, payload) = tools.calls.single()
        assertEquals("ATLASSIAN__getJiraIssue", tool)
        assertEquals(mapOf("cloudId" to "4db2a805-1111", "issueIdOrKey" to "WZ-1", "fields" to listOf("status")), payload)
    }

    @Test
    fun `a transition sends its id at the top level`() {
        val tools = answering("""{"data":{}}""")

        assertEquals(Unit, api(tools).transition("ns", "owner@example.com", "WZ-1", "31").ok())

        val (_, tool, payload) = tools.calls.single()
        assertEquals("ATLASSIAN__transitionJiraIssue", tool)
        assertEquals(mapOf("cloudId" to "4db2a805-1111", "issueIdOrKey" to "WZ-1", "transitionId" to "31"), payload)
    }

    @Test
    fun `a comment is addOrEditJiraIssueComment with a markdown commentBody`() {
        val tools = answering("""{"data":{"id":"10100"}}""")

        assertEquals(Unit, api(tools).comment("ns", "owner@example.com", "WZ-1", "PR ready").ok())

        val (_, tool, payload) = tools.calls.single()
        assertEquals("ATLASSIAN__addOrEditJiraIssueComment", tool)
        assertEquals(
            mapOf("cloudId" to "4db2a805-1111", "issueIdOrKey" to "WZ-1", "commentBody" to "PR ready", "contentFormat" to "markdown"),
            payload,
        )
    }

    @Test
    fun `without a cloud id nothing is called`() {
        val tools = FakeAppTools()
        val api = api(tools, DurableProperties(jira = DurableProperties.Jira(mode = "mcp")))

        val results = listOf(
            api.search("ns", null, "x", 5),
            api.issueStatus("ns", null, "WZ-1"),
            api.transitions("ns", null, "WZ-1"),
            api.transition("ns", null, "WZ-1", "31"),
            api.comment("ns", null, "WZ-1", "t"),
            api.create("ns", null, "WZ", "Bug", "s", "d", emptyList()),
        )

        results.forEach { assertEquals(AgentOsAppTools.NOT_CONFIGURED, assertIs<JiraResult.Failure>(it).type) }
        assertTrue(tools.calls.isEmpty())
    }
}
