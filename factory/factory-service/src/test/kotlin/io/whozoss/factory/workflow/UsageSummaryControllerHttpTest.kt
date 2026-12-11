package io.whozoss.factory.workflow

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.web.CreateWorkstreamRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus

class UsageSummaryControllerHttpTest : Neo4jDomainIntegrationTest() {
    @Autowired private lateinit var rest: TestRestTemplate
    @Autowired private lateinit var workstreams: WorkstreamService
    private val namespace = "0d4bd471-df37-43d8-a8f7-c989f95e71d7"

    @Test
    fun `summary requires mapped valid namespace and returns data envelope`() {
        workstreams.create(scope, CreateWorkstreamRequest(slug = scope.workstreamId, name = "Usage", status = "active", namespaceId = namespace))
        val response = rest.getForEntity("/api/factory/usage/summary?namespaceId=$namespace", Map::class.java)
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat((response.body?.get("data") as Map<*, *>) ["namespaceId"]).isEqualTo(namespace)
        assertThat(rest.getForEntity("/api/factory/usage/summary", String::class.java).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(rest.getForEntity("/api/factory/usage/summary?namespaceId=invalid", String::class.java).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(rest.getForEntity("/api/factory/usage/summary?namespaceId=1e5ce582-ea48-49e9-b9f8-d0a0b6f82e28", String::class.java).statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }
}
