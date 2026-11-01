package io.whozoss.durable.datadog

import com.fasterxml.jackson.databind.ObjectMapper
import kotlin.test.Test
import kotlin.test.assertEquals

class DashboardParserTest {
    private val mapper = ObjectMapper()

    private val dashboard = mapper.readTree(
        """
        {
          "id": "abc-def-ghi",
          "title": "API errors",
          "url": "/dashboard/abc-def-ghi/api-errors",
          "template_variables": [
            {"name": "env", "prefix": "env", "defaults": ["prod"]},
            {"name": "team", "prefix": "team", "default": "*"}
          ],
          "widgets": [
            {"id": 1, "definition": {"type": "timeseries", "title": "Errors (formula)", "requests": [
              {"queries": [
                {"data_source": "logs", "name": "q1", "search": {"query": "service:api status:error ${'$'}env"}},
                {"data_source": "metrics", "name": "q2", "query": "avg:system.cpu{*}"}
              ]}
            ]}},
            {"id": 2, "definition": {"type": "toplist", "title": "Legacy", "requests": [
              {"log_query": {"index": "*", "search": {"query": "service:billing ${'$'}team"}}}
            ]}},
            {"id": 3, "definition": {"type": "group", "title": "Group", "widgets": [
              {"id": 31, "definition": {"type": "list_stream", "title": "Stream", "requests": [
                {"query": {"data_source": "logs_stream", "query_string": "status:error service:worker"}}
              ]}},
              {"id": 32, "definition": {"type": "note", "content": "hello"}}
            ]}},
            {"id": 4, "definition": {"type": "log_stream", "title": "Raw", "query": "@http.status_code:5*"}},
            {"id": 5, "definition": {"type": "query_value", "title": "CPU", "requests": [{"q": "avg:system.cpu{*}"}]}}
          ]
        }
        """.trimIndent(),
    )

    @Test
    fun `extracts every log query, resolving template variables`() {
        val inspection = DashboardParser.parse(dashboard)
        assertEquals("abc-def-ghi", inspection.dashboardId)
        assertEquals("API errors", inspection.title)
        assertEquals(
            listOf(
                "1" to "service:api status:error env:prod",
                "2" to "service:billing",
                "31" to "status:error service:worker",
                "4" to "@http.status_code:5*",
            ),
            inspection.sources.map { it.id to it.query },
        )
    }

    @Test
    fun `lists the widgets without a log query`() {
        assertEquals(listOf("note 32", "CPU"), DashboardParser.parse(dashboard).ignoredWidgets)
    }
}
