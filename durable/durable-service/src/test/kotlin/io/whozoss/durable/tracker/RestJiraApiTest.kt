package io.whozoss.durable.tracker

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.support.FakeAppTools
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * [RestJiraApi] on answers shaped like the ones of the Jira Cloud REST API v3, as AgentOS's HTTP_API integration renders
 * them (compact JSON in `output`; `Created\n<json>` for a 201, `No content` for a 204; an error is
 * `success=false` with AgentOS's `errorType` and `HTTP <code>: <body>`).
 */
class RestJiraApiTest {
    private val mapper = jacksonObjectMapper()
    private val properties = DurableProperties(jira = DurableProperties.Jira(integration = "JIRA"))

    private fun api(tools: FakeAppTools) = RestJiraApi(properties.jira, tools)

    private fun answering(output: String, structured: JsonNode? = null) =
        FakeAppTools { _, _ -> AppToolResult(true, output, structured) }

    private fun failing(type: String, message: String) =
        FakeAppTools { _, _ -> AppToolResult(false, message, errorType = type, errorMessage = message) }

    @Suppress("UNCHECKED_CAST")
    private fun <T> JiraResult<T>.ok(): T = (assertIs<JiraResult.Ok<*>>(this) as JiraResult.Ok<T>).value

    private fun JiraResult<*>.failure(): JiraResult.Failure = assertIs<JiraResult.Failure>(this)

    // ---------------------------------------------------------------------------------------------
    // search
    // ---------------------------------------------------------------------------------------------

    private val searchAnswer = """
        {"issues":[{"id":"10042","key":"CS-12","fields":{
          "summary":"Export fails for Acme",
          "status":{"self":"https://acme.atlassian.net/rest/api/3/status/10000","description":"","name":"To Do","id":"10000",
            "statusCategory":{"id":2,"key":"new","colorName":"blue-gray","name":"To Do"}},
          "priority":{"self":"https://acme.atlassian.net/rest/api/3/priority/2","name":"High","id":"2"},
          "assignee":{"accountId":"5b10ac8d82e05b22cc7d4ef5","emailAddress":"jane@acme.com","displayName":"Jane Doe","active":true},
          "description":{"type":"doc","version":1,"content":[
            {"type":"paragraph","content":[{"type":"text","text":"Steps: open export."},{"type":"hardBreak"},{"type":"text","text":"Contact jane@acme.com"}]},
            {"type":"codeBlock","attrs":{"language":"text"},"content":[{"type":"text","text":"NPE at Export.kt:12"}]}]},
          "created":"2026-01-01T09:00:00.000+0000","updated":"2026-01-01T09:30:00.000+0200"}}],
         "nextPageToken":"CAEaAggD","isLast":false}
    """.trimIndent().replace("\n", "")

    @Test
    fun `search sends the operation payload and reads the search jql answer`() {
        val tools = answering(searchAnswer)

        // A page of one: the answer says there is more, and one issue is all that was asked for.
        val parsed = api(tools).search("ns", "csm@example.com", "(filter = 10042) AND statusCategory != Done", 1).ok()

        val (owner, tool, payload) = tools.calls.single()
        assertEquals("csm@example.com", owner)
        assertEquals("JIRA__searchIssues", tool)
        assertEquals(
            mapOf(
                "jql" to "(filter = 10042) AND statusCategory != Done",
                "fields" to "summary,status,priority,assignee,description,issuetype,components,labels,created,updated",
                "maxResults" to 1,
            ),
            payload,
        )

        assertTrue(parsed.recognised)
        assertTrue(parsed.more, "isLast=false: there is more")
        val issue = parsed.issues.single()
        assertEquals("CS-12", issue.key)
        assertEquals("Export fails for Acme", issue.summary)
        assertEquals("To Do", issue.status)
        assertEquals("High", issue.priority)
        assertEquals("Jane Doe", issue.assignee)
        assertEquals("Steps: open export.\nContact jane@acme.com\nNPE at Export.kt:12", issue.description)
        assertEquals(Instant.parse("2026-01-01T09:00:00Z"), issue.created)
        assertEquals(Instant.parse("2026-01-01T07:30:00Z"), issue.updated)
    }

    @Test
    fun `search falls back to POST body when searchIssues requires a body, and remembers the variant`() {
        val tools = FakeAppTools { _, payload ->
            if ("body" !in payload) AppToolResult(false, "'body' is required for this operation", errorType = "INVALID_INPUT", errorMessage = "'body' is required for this operation")
            else AppToolResult(true, "{\"issues\":[],\"isLast\":true}")
        }
        val client = api(tools)

        client.search("ns", null, "project = CS", 10).ok()
        client.search("ns", null, "project = CS", 10).ok()

        assertEquals(3, tools.calls.size, "second search uses the remembered POST_BODY variant directly")
        assertEquals(mapOf("jql" to "project = CS", "fields" to JiraFields.LIST, "maxResults" to 10), tools.calls.last().third["body"])
    }

    @Test
    fun `search falls back to the official v3 operation with list fields when compact operation is unavailable`() {
        val tools = FakeAppTools { tool, _ ->
            if (tool.endsWith("__searchIssues")) AppToolResult(false, "not installed", errorType = "TOOL_NOT_AVAILABLE")
            else AppToolResult(true, "{\"issues\":[],\"isLast\":true}")
        }

        api(tools).search("ns", null, "project = CS", 10).ok()

        assertEquals(listOf("JIRA__searchIssues", "JIRA__searchAndReconsileIssuesUsingJql"), tools.calls.map { it.second })
        assertEquals(JiraFields.LIST, tools.calls.last().third["fields"])
    }

    @Test
    fun `the last page is complete, an empty one too, the page size is bounded`() {
        val last = answering("""{"issues":[{"id":"1","key":"CS-1","fields":{"summary":"a"}}],"isLast":true}""")
        val page = api(last).search("ns", null, "x", 500).ok()
        assertEquals(false, page.more)
        assertTrue(page.recognised)
        assertEquals(100, last.calls.single().third["maxResults"], "the API accepts 100 at most")

        val empty = api(answering("""{"issues":[],"isLast":true}""")).search("ns", null, "x", 10).ok()
        assertTrue(empty.recognised && empty.issues.isEmpty() && !empty.more)
    }

    @Test
    fun `a structured output is read like a text`() {
        val node = mapper.readTree("""{"issues":[{"key":"CS-5","fields":{"summary":"s"}}],"isLast":true}""")

        assertEquals("CS-5", api(answering("", node)).search("ns", null, "x", 10).ok().issues.single().key)
    }

    @Test
    fun `an answer that is not the plain API document falls back to the tolerant reader`() {
        val wrapped = mapper.writeValueAsString(
            mapOf("content" to listOf(mapOf("type" to "text", "text" to """{"issues":[{"key":"CS-7","fields":{"summary":"wrapped"}}],"isLast":true}"""))),
        )
        val parsed = api(answering(wrapped)).search("ns", null, "x", 10).ok()
        assertTrue(parsed.recognised)
        assertEquals("CS-7", parsed.issues.single().key)

        // Plain text keys: understood, but never claimed complete.
        val text = api(answering("Found 1 issue:\nCS-8 Crash on login")).search("ns", null, "x", 10).ok()
        assertEquals(false, text.recognised)
        assertEquals("CS-8", text.issues.single().key)
    }

    @Test
    fun `an answer cut by maxResponseChars automatically steps down page size and paginates via nextPageToken`() {
        val cut = searchAnswer.take(120) + "... [truncated: showing 120 of 5400 chars; narrow with keepPaths or paginate]"
        val page1 = """{"issues":[{"id":"1","key":"CS-1","fields":{"summary":"First"}}],"nextPageToken":"tok-2","isLast":false}"""
        val page2 = """{"issues":[{"id":"2","key":"CS-2","fields":{"summary":"Second"}}],"isLast":true}"""
        val tools = FakeAppTools { _, payload ->
            val max = payload["maxResults"] as? Int ?: 50
            val token = payload["nextPageToken"] as? String
            when {
                max > 5 -> AppToolResult(true, cut)
                token == null -> AppToolResult(true, page1)
                else -> AppToolResult(true, page2)
            }
        }

        val parsed = api(tools).search("ns", null, "x", 10).ok()
        assertEquals(listOf("CS-1", "CS-2"), parsed.issues.map { it.key })
        assertTrue(parsed.recognised)
    }

    @Test
    fun `an answer still cut at minimal page size even in slim mode is refused, not guessed`() {
        val cut = searchAnswer.take(120) + "... [truncated: showing 120 of 5400 chars; narrow with keepPaths or paginate]"

        val failure = api(answering(cut)).search("ns", null, "x", 50).failure()

        assertEquals(RestJiraApi.TRUNCATED, failure.type)
        assertTrue("maxResponseChars" in failure.message!!)
    }

    @Test
    fun `a 4xx rendered by AgentOS keeps its type and its body`() {
        val body = """HTTP 400: {"errorMessages":["Error in the JQL Query: The quoted string 'x' has not been completed."],"errors":{}}"""

        val failure = api(failing("HTTP_CLIENT_ERROR", body)).search("ns", null, "x", 50).failure()

        assertEquals("HTTP_CLIENT_ERROR", failure.type)
        assertTrue("Error in the JQL Query" in failure.message!!)
        assertEquals(
            "Jira: could not search (HTTP_CLIENT_ERROR): ${body.take(300)}",
            failure.describe("search"),
        )

        val unauthorized = api(failing("AUTHORIZATION_REQUIRED", "No usable 'JIRA_BASIC' credential for this user")).search("ns", null, "x", 5).failure()
        assertEquals("AUTHORIZATION_REQUIRED", unauthorized.type)
    }

    // ---------------------------------------------------------------------------------------------
    // issue status, transitions
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `the status of a ticket is read from the fields`() {
        val tools = answering("""{"expand":"renderedFields,names","id":"10042","self":"https://acme.atlassian.net/rest/api/3/issue/10042","key":"CS-1","fields":{"status":{"name":"In Progress","id":"3"}}}""")

        assertEquals("In Progress", api(tools).issueStatus("ns", "csm@example.com", "CS-1").ok())

        val (owner, tool, payload) = tools.calls.single()
        assertEquals("csm@example.com", owner)
        assertEquals("JIRA__getIssue", tool)
        assertEquals(mapOf("issueIdOrKey" to "CS-1", "fields" to "status"), payload)

        assertEquals("HTTP_CLIENT_ERROR", api(failing("HTTP_CLIENT_ERROR", "HTTP 404: no such issue")).issueStatus("ns", null, "CS-9").failure().type)
    }

    private val transitionsAnswer = """
        {"expand":"transitions","transitions":[
          {"id":"11","name":"Start progress","to":{"self":"https://acme.atlassian.net/rest/api/3/status/3","description":"","name":"In Progress","id":"3",
            "statusCategory":{"id":4,"key":"indeterminate","name":"In Progress"}},"hasScreen":false,"isGlobal":false,"isInitial":false,"isAvailable":true},
          {"id":"21","name":"Send to review","to":{"name":"Technical Review","id":"10001"},"hasScreen":false}]}
    """.trimIndent().replace("\n", "")

    @Test
    fun `the transitions of a ticket give their id, name and target status`() {
        val tools = answering(transitionsAnswer)

        val transitions = api(tools).transitions("ns", "csm@example.com", "CS-1").ok()

        assertEquals(listOf(JiraTransition("11", "Start progress", "In Progress"), JiraTransition("21", "Send to review", "Technical Review")), transitions)
        val (_, tool, payload) = tools.calls.single()
        assertEquals("JIRA__getTransitions", tool)
        assertEquals(mapOf("issueIdOrKey" to "CS-1"), payload)
    }

    @Test
    fun `no available transition is an empty list, an answer without the list is an explicit failure`() {
        assertTrue(api(answering("""{"expand":"transitions","transitions":[]}""")).transitions("ns", null, "CS-1").ok().isEmpty())

        val unreadable = api(answering("{}")).transitions("ns", null, "CS-1").failure()
        assertEquals(RestJiraApi.UNREADABLE, unreadable.type)
    }

    @Test
    fun `a transition is applied with its id in the request body, an empty 204 is a success`() {
        val tools = answering("No content")

        assertEquals(Unit, api(tools).transition("ns", "csm@example.com", "CS-1", "11").ok())

        val (owner, tool, payload) = tools.calls.single()
        assertEquals("csm@example.com", owner)
        assertEquals("JIRA__doTransition", tool)
        assertEquals(mapOf("issueIdOrKey" to "CS-1", "body" to mapOf("transition" to mapOf("id" to "11"))), payload)

        val refused = api(failing("HTTP_CLIENT_ERROR", "HTTP 400: {\"errorMessages\":[\"Transition id '11' is not valid for this issue.\"]}"))
            .transition("ns", null, "CS-1", "11").failure()
        assertEquals("HTTP_CLIENT_ERROR", refused.type)
        assertTrue("not valid" in refused.message!!)
        assertEquals("FORBIDDEN", api(failing("FORBIDDEN", "HTTP 403: refused")).transition("ns", null, "CS-1", "11").failure().type)
    }

    // ---------------------------------------------------------------------------------------------
    // comment, create
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `a comment is sent as an ADF document under the body of the body`() {
        val tools = answering("Created\n{\"id\":\"10100\",\"self\":\"https://acme.atlassian.net/rest/api/3/issue/10042/comment/10100\"}")

        assertEquals(Unit, api(tools).comment("ns", "csm@example.com", "CS-1", "PR ready:\n\n```\nhttps://github.com/acme/api/pull/7\n```").ok())

        val (_, tool, payload) = tools.calls.single()
        assertEquals("JIRA__addComment", tool)
        assertEquals(setOf("issueIdOrKey", "body"), payload.keys)
        val adf = mapper.valueToTree<JsonNode>((payload["body"] as Map<*, *>)["body"])
        assertEquals("doc", adf["type"].asText())
        assertEquals(1, adf["version"].asInt())
        assertEquals(listOf("paragraph", "codeBlock"), adf["content"].map { it["type"].asText() })
    }

    @Test
    fun `a ticket is created with the fields of the API and its key read from the 201`() {
        val tools = answering("Created\n{\"id\":\"10001\",\"key\":\"BUG-77\",\"self\":\"https://acme.atlassian.net/rest/api/3/issue/10001\"}")

        val key = api(tools).create("ns", "owner@example.com", "BUG", "Bug", "A title", "Body line\n\n```\nstack\n```", listOf("coday-durable", "durable-x-0")).ok()

        assertEquals("BUG-77", key)
        val (owner, tool, payload) = tools.calls.single()
        assertEquals("owner@example.com", owner)
        assertEquals("JIRA__createIssue", tool)
        assertEquals(setOf("body"), payload.keys)
        val fields = mapper.valueToTree<JsonNode>((payload["body"] as Map<*, *>)["fields"])
        assertEquals("BUG", fields["project"]["key"].asText())
        assertEquals("Bug", fields["issuetype"]["name"].asText())
        assertEquals("A title", fields["summary"].asText())
        assertEquals(listOf("coday-durable", "durable-x-0"), fields["labels"].map { it.asText() })
        assertEquals("doc", fields["description"]["type"].asText())
        assertEquals(listOf("paragraph", "codeBlock"), fields["description"]["content"].map { it["type"].asText() })
    }

    @Test
    fun `a creation refused by Jira, or answered without a key of the project, never gives a key`() {
        val invalid = failing("HTTP_CLIENT_ERROR", """HTTP 400: {"errorMessages":[],"errors":{"issuetype":"The issue type selected is invalid."}}""")
        val refused = api(invalid).create("ns", null, "BUG", "Nope", "t", "d", emptyList()).failure()
        assertEquals("HTTP_CLIENT_ERROR", refused.type)
        assertTrue("issue type selected is invalid" in refused.message!!)

        val otherProject = api(answering("Created\n{\"id\":\"1\",\"key\":\"OTHER-3\"}")).create("ns", null, "BUG", "Bug", "t", "d", emptyList()).failure()
        assertEquals(RestJiraApi.NO_ISSUE_KEY, otherProject.type)
        assertEquals(RestJiraApi.NO_ISSUE_KEY, api(answering("nothing")).create("ns", null, "BUG", "Bug", "t", "d", emptyList()).failure().type)
    }

    @Test
    fun `the integration name drives the tool prefix`() {
        val renamed = DurableProperties(jira = DurableProperties.Jira(integration = "JIRA_PROD"))
        val tools = answering(transitionsAnswer)

        RestJiraApi(renamed.jira, tools).transitions("ns", null, "CS-1").ok()

        assertEquals("JIRA_PROD__getTransitions", tools.calls.single().second)
    }
}
