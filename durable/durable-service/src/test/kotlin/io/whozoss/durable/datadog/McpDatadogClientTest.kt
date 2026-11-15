package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.agentos.AppToolResult
import io.whozoss.durable.agentos.AppTools
import io.whozoss.durable.config.DurableProperties
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class McpDatadogClientTest {
    private val mapper = jacksonObjectMapper()
    private val from = Instant.parse("2026-11-02T10:00:00Z")
    private val to = Instant.parse("2026-11-02T11:00:00Z")
    private val access = DatadogAccess("ns", "owner@example.com")

    private class Tools(val answer: (String, Map<String, Any?>) -> AppToolResult) : AppTools {
        val calls = mutableListOf<Pair<String, Map<String, Any?>>>()

        override fun call(namespaceId: String, owner: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
            calls += toolName to payload
            return answer(toolName, payload)
        }
    }

    private inner class Connections(private val schemas: Map<String, String> = emptyMap()) : AppConnections {
        override fun list(namespaceId: String, owner: String?): JsonNode = mapper.createArrayNode()
        override fun authorize(namespaceId: String, owner: String?, integration: String): JsonNode = mapper.createObjectNode()
        override fun tools(namespaceId: String, owner: String?, integration: String): JsonNode =
            mapper.valueToTree(schemas.map { (name, schema) -> mapOf("name" to name, "description" to "", "inputSchema" to schema) })
    }

    private fun client(tools: AppTools, connections: AppConnections = Connections()) =
        McpDatadogClient(DurableProperties(datadog = DurableProperties.Datadog(mode = "agentos")), tools, connections, mapper)

    @Test
    fun `dashboard found inside a wrapped JSON answer, id parameter taken from the schema`() {
        val tools = Tools { _, _ ->
            AppToolResult(true, """{"dashboard":{"id":"abc-123","title":"Prod","widgets":[{"id":1,"definition":{"type":"log_stream","query":"service:api status:error"}}]}}""")
        }
        val schema = """{"type":"object","properties":{"dashboardId":{"type":"string"}}}"""
        val dashboard = client(tools, Connections(mapOf("DATADOG__get_datadog_dashboard" to schema))).getDashboard("abc-123", access)

        assertEquals("abc-123", tools.calls.single().second["dashboardId"])
        val inspection = DashboardParser.parse(dashboard)
        assertEquals("Prod", inspection.title)
        assertEquals("service:api status:error", inspection.sources.single().query)
    }

    @Test
    fun `logs in the API v2 shape and in flat rows, outside the window dropped`() {
        val api = """{"data":[{"id":"l1","attributes":{"timestamp":"2026-11-02T10:05:00Z","service":"api","status":"error","message":"boom","attributes":{"error":{"kind":"NPE"}}}}]}"""
        assertEquals("NPE", client(Tools { _, _ -> AppToolResult(true, api) }).searchLogs("q", from, to, 100, access).events.single().errorKind)

        val flat = """{"logs":[
            {"timestamp":"2026-11-02T10:10:00Z","service":"api","status":"error","message":"one","error.kind":"Timeout"},
            {"timestamp":"2026-11-02T09:00:00Z","service":"api","status":"error","message":"too old"}
        ]}"""
        val events = client(Tools { _, _ -> AppToolResult(true, flat) }).searchLogs("q", from, to, 100, access).events
        assertEquals(listOf("one"), events.map { it.message })
        assertEquals("Timeout", events.single().errorKind)
    }

    @Test
    fun `logs as a TSV table and as YAML`() {
        val tsv = "Found 2 logs\ntimestamp\tservice\tstatus\tmessage\n2026-11-02T10:01:00Z\tapi\terror\tfirst\terr\n2026-11-02 10:02:00\tweb\twarn\tsecond\n"
        val events = client(Tools { _, _ -> AppToolResult(true, tsv) }).searchLogs("q", from, to, 100, access).events
        assertEquals(listOf("first\terr", "second"), events.map { it.message })
        assertEquals("web", events[1].service)

        val yaml = "logs:\n  - timestamp: '2026-11-02T10:03:00Z'\n    service: api\n    message: from yaml\n"
        assertEquals("from yaml", client(Tools { _, _ -> AppToolResult(true, yaml) }).searchLogs("q", from, to, 100, access).events.single().message)
    }

    @Test
    fun `empty Datadog MCP envelope gives an empty page`() {
        val envelope = """
            <METADATA>
              <displayed_items>0</displayed_items>
              <count>0</count>
              <logs_explorer_url>https://app.datadoghq.eu/logs?from_ts=1793826972591&live=false&query=%28%2A%29+status%3A%28error+OR+critical+OR+alert+OR+emergency%29&stream_sort=asc&to_ts=1793830572591</logs_explorer_url>
            </METADATA>
            <TSV_DATA>
            </TSV_DATA>
        """.trimIndent()
        val page = client(Tools { _, _ -> AppToolResult(true, envelope) }).searchLogs("q", from, to, 100, access)
        assertTrue(page.events.isEmpty())
    }

    @Test
    fun `Datadog MCP envelope with rows reads only the TSV block`() {
        val envelope = "<METADATA>\n  <displayed_items>2</displayed_items>\n  <count>2</count>\n  <logs_explorer_url>https://app.datadoghq.eu/logs?query=a,b</logs_explorer_url>\n</METADATA>\n" +
            "<TSV_DATA>\ntimestamp\tservice\tstatus\tmessage\n" +
            "2026-11-02T10:01:00Z\tapi\terror\tfirst\n" +
            "2026-11-02T10:02:00Z\tweb\tcritical\tsecond\n</TSV_DATA>\n"
        val events = client(Tools { _, _ -> AppToolResult(true, envelope) }).searchLogs("q", from, to, 100, access).events
        assertEquals(listOf("first", "second"), events.map { it.message })
        assertEquals(listOf("api", "web"), events.map { it.service })
    }

    @Test
    fun `time window sent in the schema's names and types`() {
        val tools = Tools { _, _ -> AppToolResult(true, """{"logs":[]}""") }
        val schema = """{"properties":{"query":{"type":"string"},"start_time":{"type":"integer","description":"epoch milliseconds"},"end_time":{"type":"integer"},"max_results":{"type":"integer"}}}"""
        val page = client(tools, Connections(mapOf("DATADOG__search_datadog_logs" to schema))).searchLogs("service:api", from, to, 50, access)

        assertTrue(page.events.isEmpty())
        val payload = tools.calls.single().second
        assertEquals(from.toEpochMilli(), payload["start_time"])
        assertEquals(to.epochSecond, payload["end_time"])
        assertEquals(50, payload["max_results"])
    }

    @Test
    fun `a missing connection says where to connect`() {
        val tools = Tools { _, _ -> AppToolResult(false, "", errorType = "AUTHORIZATION_REQUIRED", errorMessage = "No usable credential") }
        val e = assertFailsWith<IllegalStateException> { client(tools).searchLogs("q", from, to, 10, access) }
        assertTrue(e.message!!.contains("Connections"))
    }
}
