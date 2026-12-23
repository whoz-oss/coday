package io.whozoss.factory.workflow

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import io.whozoss.factory.workstream.persistence.Neo4jWorkstreamRepository
import io.whozoss.factory.workstream.web.CreateWorkstreamRequest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.http.HttpStatus

class UsageSummaryControllerHttpTest : Neo4jDomainIntegrationTest() {
    @Autowired private lateinit var rest: TestRestTemplate
    @Autowired private lateinit var workstreams: WorkstreamService
    @Autowired private lateinit var workstreamRepository: Neo4jWorkstreamRepository
    private val namespace = "0d4bd471-df37-43d8-a8f7-c989f95e71d7"
    private val unmapped = "1e5ce582-ea48-49e9-b9f8-d0a0b6f82e28"

    @Test
    fun `summary requires a valid namespace and returns data envelope for a mapped one`() {
        workstreams.create(scope, CreateWorkstreamRequest(slug = scope.workstreamId, name = "Usage", status = "active", namespaceId = namespace))
        val response = rest.getForEntity("/api/factory/usage/summary?namespaceId=$namespace", Map::class.java)
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat((response.body?.get("data") as Map<*, *>) ["namespaceId"]).isEqualTo(namespace)
        assertThat(rest.getForEntity("/api/factory/usage/summary", String::class.java).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(rest.getForEntity("/api/factory/usage/summary?namespaceId=invalid", String::class.java).statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
    }

    @Test
    fun `summary of an unmapped namespace is an empty 200 without creating a mapping`() {
        val response = rest.getForEntity("/api/factory/usage/summary?namespaceId=${unmapped.uppercase()}", Map::class.java)
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val data = response.body?.get("data") as Map<*, *>
        assertThat(data["namespaceId"]).isEqualTo(unmapped)
        assertThat(data["byWorkflow"] as Map<*, *>).isEmpty()
        assertThat(data["workflowStates"] as Map<*, *>).isEmpty()
        assertThat(data["unavailableWorkflowIds"] as List<*>).isEmpty()
        val total = data["total"] as Map<*, *>
        assertThat(listOf("cost", "unknownCostCount", "totalTokens", "inputTokens", "outputTokens").map { (total[it] as Number).toDouble() })
            .containsOnly(0.0)
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, unmapped)).isEmpty()
    }

    @Test
    fun `summary does not disclose a mapping of another organization`() {
        workstreamRepository.create(
            TenantScope("org-other", "foreign"),
            Workstream("org-other", "foreign", unmapped, "Foreign workstream", WorkstreamStatus.ACTIVE),
        )
        val response = rest.getForEntity("/api/factory/usage/summary?namespaceId=$unmapped", Map::class.java)
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val data = response.body?.get("data") as Map<*, *>
        assertThat(data["byWorkflow"] as Map<*, *>).isEmpty()
        assertThat(data["workflowStates"] as Map<*, *>).isEmpty()
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, unmapped)).isEmpty()
        assertThat(workstreamRepository.findDomainsByNamespace("org-other", unmapped)).hasSize(1)
    }
}
