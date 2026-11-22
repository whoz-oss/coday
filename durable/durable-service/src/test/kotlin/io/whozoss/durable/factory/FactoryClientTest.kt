package io.whozoss.durable.factory

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.whozoss.durable.config.DurableProperties
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.Test

class FactoryClientTest {
    private val json = ObjectMapper()

    /** ("METHOD /path", body) of every request reaching the fake Factory, in order. */
    private val requests = mutableListOf<Pair<String, JsonNode?>>()
    private var reply: (String) -> Pair<Int, String> = { 404 to "{}" }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val raw = exchange.requestBody.readAllBytes()
            val call = "${exchange.requestMethod} ${exchange.requestURI.path}"
            synchronized(requests) { requests.add(call to raw.takeIf { it.isNotEmpty() }?.let { json.readTree(it) }) }
            val (status, text) = reply(call)
            val bytes = text.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    @AfterTest
    fun stop() = server.stop(0)

    private val client = FactoryClient(
        DurableProperties(factory = DurableProperties.Factory(url = "http://127.0.0.1:${server.address.port}")),
    )

    private val definitionsPath = "GET /api/factory/workflow-definitions"
    private val startPath = "POST /api/factory/workstream-service/workflows"
    private val hash110 = "a".repeat(64)
    private val hash19 = "b".repeat(64)
    private val hash1100 = "c".repeat(64)
    private val hashBug = "d".repeat(64)

    private val registry = """{"data":{"items":[
        {"workflowType":"bug-fix","version":"1.1.0","definitionHash":"$hashBug","definition":{"title":"Bug fix"}},
        {"workflowType":"accessibility-ticket","version":"1.9.0","definitionHash":"$hash19","title":"A11y"},
        {"workflowType":"accessibility-ticket","version":"1.10.0","definitionHash":"$hash1100"},
        {"workflowType":"accessibility-ticket","version":"1.1.0","definitionHash":"$hash110"},
        {"version":"9.9.9"}
    ]}}"""

    private fun starts() = requests.filter { it.first == startPath }

    // --- definitions ------------------------------------------------------------------------------------------

    @Test
    fun `definitions lists the registered types sorted by type then version, newest first, with their title`() {
        reply = { call -> if (call == definitionsPath) 200 to registry else 404 to "{}" }

        val options = client.definitions()

        assertEquals(
            listOf("accessibility-ticket@1.10.0", "accessibility-ticket@1.9.0", "accessibility-ticket@1.1.0", "bug-fix@1.1.0"),
            options.map { "${it.workflowType}@${it.version}" },
        )
        assertEquals("Bug fix", options.last().title) // read from definition.title
        assertEquals("A11y", options[1].title) // read from title
        assertEquals(hashBug, options.last().definitionHash)
    }

    @Test
    fun `definitions reads a bare array or an items envelope too`() {
        reply = { 200 to """[{"workflowType":"bug-fix","version":"1.0.0"}]""" }
        assertEquals(listOf("bug-fix"), client.definitions().map { it.workflowType })
        reply = { 200 to """{"items":[{"workflowType":"x","version":"2"}]}""" }
        assertEquals(listOf("x"), client.definitions().map { it.workflowType })
    }

    @Test
    fun `definitions answers empty, never fails, when Factory does not answer`() {
        reply = { 500 to "{}" }
        assertTrue(client.definitions().isEmpty())
    }

    // --- start ------------------------------------------------------------------------------------------------

    @Test
    fun `a bare type is sent as is in one request, without reading the registry`() {
        reply = { call -> if (call == startPath) 201 to """{"data":{"workflowId":"wf-1"}}""" else 404 to "{}" }

        val started = client.start("ns", "bug-fix", "Export fails", "CS-1", "key-1")

        assertEquals("wf-1", started.workflowId)
        assertEquals(listOf(startPath), requests.map { it.first })
        val body = starts().single().second!!
        assertEquals("bug-fix", body.path("workflowType").asText())
        assertEquals(setOf("workflowType", "title", "ticket"), body.fieldNames().asSequence().toSet())
    }

    @Test
    fun `a blank type falls back to bug-fix`() {
        reply = { call -> if (call == startPath) 201 to """{"data":{"workflowId":"wf-1"}}""" else 404 to "{}" }

        client.start("ns", "  ", "t", "CS-1", "key-1")

        assertEquals("bug-fix", starts().single().second!!.path("workflowType").asText())
    }

    @Test
    fun `type@version is split and pinned with the version and hash of the registry`() {
        reply = { call ->
            when (call) {
                definitionsPath -> 200 to registry
                startPath -> 201 to """{"data":{"workflowId":"wf-2"}}"""
                else -> 404 to "{}"
            }
        }

        val started = client.start("ns", "accessibility-ticket@1.9.0", "t", "CS-1", "key-1")

        assertEquals("wf-2", started.workflowId)
        assertEquals(listOf(definitionsPath, startPath), requests.map { it.first })
        val body = starts().single().second!!
        assertEquals("accessibility-ticket", body.path("workflowType").asText()) // Factory refuses an '@' in the type
        assertEquals("1.9.0", body.path("definitionVersion").asText())
        assertEquals(hash19, body.path("definitionHash").asText())
    }

    @Test
    fun `a version Factory does not know starts nothing and says why`() {
        reply = { call -> if (call == definitionsPath) 200 to registry else 404 to "{}" }

        val started = client.start("ns", "accessibility-ticket@9.9.9", "t", "CS-1", "key-1")

        assertNull(started.workflowId)
        assertTrue("accessibility-ticket@9.9.9" in started.error!!, started.error)
        assertTrue(starts().isEmpty())
    }

    @Test
    fun `an ambiguous bare type is asked again pinned on its latest version, read as numbers`() {
        var posts = 0
        reply = { call ->
            when (call) {
                startPath -> if (++posts == 1) {
                    409 to """{"error":{"code":"WORKFLOW_DEFINITION_AMBIGUOUS","message":"WORKFLOW_DEFINITION_AMBIGUOUS"}}"""
                } else {
                    201 to """{"data":{"workflowId":"wf-3"}}"""
                }
                definitionsPath -> 200 to registry
                else -> 404 to "{}"
            }
        }

        val started = client.start("ns", "accessibility-ticket", "t", "CS-1", "key-1")

        assertEquals("wf-3", started.workflowId)
        assertEquals(listOf(startPath, definitionsPath, startPath), requests.map { it.first })
        assertTrue(starts().first().second!!.path("definitionVersion").isMissingNode)
        val retry = starts().last().second!!
        assertEquals("1.10.0", retry.path("definitionVersion").asText()) // not 1.9.0: 10 > 9
        assertEquals(hash1100, retry.path("definitionHash").asText())
        assertEquals("accessibility-ticket", retry.path("workflowType").asText())
    }

    @Test
    fun `any other refusal of Factory is reported as is, without a second request`() {
        reply = { call -> if (call == startPath) 400 to """{"error":{"code":"INVALID_START_REQUEST","message":"workflowType is invalid."}}""" else 404 to "{}" }

        val started = client.start("ns", "bug-fix", "t", "CS-1", "key-1")

        assertNull(started.workflowId)
        assertTrue("400" in started.error!! && "workflowType is invalid" in started.error!!, started.error)
        assertEquals(listOf(startPath), requests.map { it.first })
    }

    @Test
    fun `the pull request Factory read from its open-pull-request evidence wins`() {
        val data = json.readTree(
            """{"state":"existing","pullRequest":{"url":"https://github.com/acme/api/pull/42","number":42,"stepId":"open-pr"},
               "note":"see https://github.com/acme/api/pull/7"}""",
        )
        assertEquals("https://github.com/acme/api/pull/42" to 42, FactoryClient.pullRequestOf(data))
    }

    @Test
    fun `a number missing from the declared PR is read from its URL`() {
        val data = json.readTree("""{"pullRequest":{"url":"https://github.com/acme/api/pull/9"}}""")
        assertEquals("https://github.com/acme/api/pull/9" to 9, FactoryClient.pullRequestOf(data))
    }

    @Test
    fun `without a declared PR, the last URL in the document is the fallback`() {
        val data = json.readTree("""{"pullRequest":null,"a":"https://github.com/acme/api/pull/3","b":"https://github.com/acme/api/pull/5"}""")
        assertEquals("https://github.com/acme/api/pull/5" to 5, FactoryClient.pullRequestOf(data))
        assertNull(FactoryClient.pullRequestOf(json.readTree("""{"status":"running"}""")))
    }

    @Test
    fun `start and get go through AgentOS FACTORY_WORKSTREAM with Idempotency-Key when appTools is wired`() {
        val tools = io.whozoss.durable.support.FakeAppTools { tool, _ ->
            when (tool) {
                "FACTORY_WORKSTREAM__start_workflow" ->
                    io.whozoss.durable.agentos.AppToolResult(true, "Created\n{\"data\":{\"workflowId\":\"wf-ao-1\"}}")
                "FACTORY_WORKSTREAM__get_workflow" ->
                    io.whozoss.durable.agentos.AppToolResult(
                        true,
                        """{"data":{"state":"existing","status":"completed","pullRequest":{"url":"https://github.com/acme/api/pull/12","number":12}}}""",
                    )
                else -> io.whozoss.durable.agentos.AppToolResult(false, "", errorType = "TOOL_NOT_AVAILABLE")
            }
        }
        val viaAgentOs = FactoryClient(DurableProperties(), tools)

        val started = viaAgentOs.start("ns-1", "bug-fix", "Fix NPE", "BUG-7", "durable-fp-0", "alice")
        assertEquals("wf-ao-1", started.workflowId)
        val (startOwner, startTool, startPayload) = tools.calls.first()
        assertEquals("alice", startOwner)
        assertEquals("FACTORY_WORKSTREAM__start_workflow", startTool)
        assertEquals("ns-1", startPayload["namespaceId"])
        assertEquals("durable-fp-0", startPayload["Idempotency-Key"])
        @Suppress("UNCHECKED_CAST")
        val body = startPayload["body"] as Map<String, Any>
        assertEquals("bug-fix", body["workflowType"])
        assertEquals("BUG-7", body["ticket"])

        val state = viaAgentOs.get("ns-1", "wf-ao-1", "alice")
        assertTrue(state.exists)
        assertEquals("completed", state.status)
        assertEquals(12, state.pullRequestNumber)
        assertTrue(requests.isEmpty())
    }
}
