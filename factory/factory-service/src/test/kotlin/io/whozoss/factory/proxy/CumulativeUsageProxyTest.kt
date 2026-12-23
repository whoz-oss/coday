package io.whozoss.factory.proxy

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.ExpectedCount
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient

class CumulativeUsageProxyTest {
    @Test
    fun `union query forwards reader identity and parses every cumulative counter`() {
        val id = "00000000-0000-4000-8000-000000000001"
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        server.expect(requestTo("http://agentos.test/api/usage-records/aggregate/case-trees?caseIds=$id"))
            .andExpect(header("X-External-User-Id", "reader"))
            .andRespond(withSuccess("""{"cost":3.5,"unknownCostCount":2,"totalTokens":100,"inputTokens":60,"outputTokens":20,"cacheReadTokens":15,"cacheWriteTokens":5}""", MediaType.APPLICATION_JSON))
        val client = HttpAgentOsProxyClient(builder, "http://agentos.test")
        assertThat(client.getCumulativeUsage(listOf(id, id), "reader"))
            .isEqualTo(CumulativeUsageDto(3.5, 2, 100, 60, 20, 15, 5))
        server.verify()
    }

    @Test
    fun `opt-in query forwards the flag and decodes the per-case breakdown`() {
        val id = "00000000-0000-4000-8000-000000000001"
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        val counters = """"cost":2.0,"unknownCostCount":1,"totalTokens":10,"inputTokens":6,"outputTokens":4,"cacheReadTokens":0,"cacheWriteTokens":0,"liveTokens":4"""
        server.expect(requestTo("http://agentos.test/api/usage-records/aggregate/case-trees?caseIds=$id&includeBreakdown=true"))
            .andExpect(header("X-External-User-Id", "reader"))
            .andRespond(withSuccess("""{$counters,"byCaseId":{"$id":{$counters}}}""", MediaType.APPLICATION_JSON))
        val client = HttpAgentOsProxyClient(builder, "http://agentos.test")
        assertThat(client.getCumulativeUsage(listOf(id), "reader", includeBreakdown = true)?.byCaseId)
            .isEqualTo(mapOf(id to CumulativeUsageDto(2.0, 1, 10, 6, 4, 0, 0, 4)))
        server.verify()
    }

    @Test
    fun `legacy malformed identifiers remain unavailable without making a request`() {
        val client = HttpAgentOsProxyClient(RestClient.builder(), "http://agentos.test")
        assertThat(client.getCumulativeUsage(listOf("legacy-case"), "reader")).isNull()
        assertThat(client.readCumulativeUsage(listOf("legacy-case"), "reader")).isEqualTo(CumulativeUsageRead.Failed("INVALID_CASE_ID"))
        assertThat(client.readCumulativeUsage(emptyList(), "reader")).isEqualTo(CumulativeUsageRead.Failed("INVALID_CASE_ID"))
    }

    @Test
    fun `typed read keeps the reader header and returns the available usage`() {
        val id = "00000000-0000-4000-8000-000000000001"
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        server.expect(requestTo("http://agentos.test/api/usage-records/aggregate/case-trees?caseIds=$id&includeBreakdown=true"))
            .andExpect(header("X-External-User-Id", "reader"))
            .andRespond(withSuccess("""{"cost":1.5,"unknownCostCount":0,"totalTokens":3,"inputTokens":2,"outputTokens":1,"cacheReadTokens":0,"cacheWriteTokens":0}""", MediaType.APPLICATION_JSON))
        val client = HttpAgentOsProxyClient(builder, "http://agentos.test")
        assertThat(client.readCumulativeUsage(listOf(id), "reader", includeBreakdown = true))
            .isEqualTo(CumulativeUsageRead.Available(CumulativeUsageDto(1.5, 0, 3, 2, 1, 0, 0)))
        server.verify()
    }

    @Test
    fun `a 404 is a rejection and the nullable read stays null`() {
        val id = "00000000-0000-4000-8000-000000000001"
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        server.expect(ExpectedCount.twice(), requestTo("http://agentos.test/api/usage-records/aggregate/case-trees?caseIds=$id"))
            .andRespond(withStatus(HttpStatus.NOT_FOUND))
        val client = HttpAgentOsProxyClient(builder, "http://agentos.test")
        assertThat(client.readCumulativeUsage(listOf(id), "reader")).isEqualTo(CumulativeUsageRead.Rejected(404))
        assertThat(client.getCumulativeUsage(listOf(id), "reader")).isNull()
        server.verify()
    }

    @Test
    fun `a 403 is a rejection`() {
        val id = "00000000-0000-4000-8000-000000000001"
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        server.expect(requestTo("http://agentos.test/api/usage-records/aggregate/case-trees?caseIds=$id"))
            .andRespond(withStatus(HttpStatus.FORBIDDEN))
        val client = HttpAgentOsProxyClient(builder, "http://agentos.test")
        assertThat(client.readCumulativeUsage(listOf(id), "reader")).isEqualTo(CumulativeUsageRead.Rejected(403))
        server.verify()
    }

    @Test
    fun `another HTTP status is a failure and not a rejection`() {
        val id = "00000000-0000-4000-8000-000000000001"
        val builder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(builder).build()
        server.expect(requestTo("http://agentos.test/api/usage-records/aggregate/case-trees?caseIds=$id"))
            .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR))
        val client = HttpAgentOsProxyClient(builder, "http://agentos.test")
        assertThat(client.readCumulativeUsage(listOf(id), "reader")).isEqualTo(CumulativeUsageRead.Failed("HTTP_500"))
        server.verify()
    }
}
