package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.CumulativeUsageDto
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowProjectionRecord
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class WorkflowUsageSummaryTest {
    private val scope = TenantScope("org", "ws")
    private val repo = mockk<WorkflowRepository>()
    private val attempts = mockk<DurableAgentAttemptService>()
    private val proxy = mockk<AgentOsProxyClient>()
    private val service = WorkflowService(repo, mockk<WorkflowEvidenceRepository>(), mockk<HumanInteractionRepository>(),
        mockk<WorkflowSseHub>(relaxed = true), agentOsProxyClient = proxy, durableAgentAttemptService = attempts)

    private fun projection(id: String, status: String = "running") = WorkflowProjectionRecord(
        "ns", id, "2", 1, id, status, emptyMap(), null, null, null, null, null, null, "active",
    )

    @Test
    fun `summary includes active and removed attempts with stable field sums and no run cost reads`() {
        every { repo.listProjections(scope, "ns", "active") } returns listOf(projection("a"), projection("empty"))
        every { repo.listProjections(scope, "ns", "removed") } returns listOf(projection("b", "completed"))
        every { attempts.findByWorkflow(scope, "ns", "a") } returns listOf(DurableAgentAttempt("one", "case-a", "ns", "a", "s", 1, "Dev", rootCaseId = "root"))
        every { attempts.findByWorkflow(scope, "ns", "b") } returns listOf(DurableAgentAttempt("two", "case-b", "ns", "b", "s", 1, "Dev", rootCaseId = "root"))
        every { attempts.findByWorkflow(scope, "ns", "empty") } returns emptyList()
        every { repo.findInstance(scope, "ns", "empty") } returns null
        val a = CumulativeUsageDto(2.0, 1, 100, 60, 40, 0, 0)
        val b = CumulativeUsageDto(3.0, 0, 200, 120, 80, 0, 0)
        every { proxy.getCumulativeUsage(any(), "reader", true) } returns a.copy(byCaseId = mapOf("case-a" to a, "case-b" to b))
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(result.byWorkflow.keys).containsExactly("a", "empty", "b")
        assertThat(result.byWorkflow.getValue("b").removed).isTrue()
        assertThat(result.byWorkflow.getValue("empty").cost).isZero()
        assertThat(result.total.cost).isEqualTo(5.0)
        assertThat(result.total.totalTokens).isEqualTo(300)
        assertThat(result.total.unknownCostCount).isEqualTo(1)
        assertThat(result.workflowStates.getValue("b").lifecycle).isEqualTo("removed")
        verify(exactly = 1) { proxy.getCumulativeUsage(match { it.toSet() == setOf("case-a", "case-b") }, "reader", true) }
        verify(exactly = 0) { proxy.getRunCost(any(), any()) }
    }

    @Test
    fun `chunks independent families without splitting and includes breakdown`() {
        val ids = listOf("a", "b", "c")
        every { repo.listProjections(scope, "ns", "active") } returns ids.map { projection(it) }
        every { repo.listProjections(scope, "ns", "removed") } returns emptyList()
        val sizes = mapOf("a" to 120, "b" to 90, "c" to 30)
        for ((id, count) in sizes) {
            every { attempts.findByWorkflow(scope, "ns", id) } returns (1..count).map { index ->
                DurableAgentAttempt("$id-$index", "$id-case-$index", "ns", id, "s", index, "Dev", rootCaseId = "$id-root")
            }
        }
        val leaf = CumulativeUsageDto(1.0, 0, 1, 1, 0, 0, 0)
        val requested = mutableListOf<List<String>>()
        every { proxy.getCumulativeUsage(any(), "reader", true) } answers {
            val chunk = firstArg<List<String>>()
            requested.add(chunk)
            leaf.copy(byCaseId = chunk.associateWith { leaf })
        }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested.map { it.size }).containsExactly(120, 120)
        assertThat(result.total.cost).isEqualTo(240.0)
        assertThat(result.unavailableWorkflowIds).isEmpty()
        verify(exactly = 0) { proxy.getRunCost(any(), any()) }
    }

    @Test
    fun `missing breakdown and parent fragments are unavailable with lifecycle preserved`() {
        every { repo.listProjections(scope, "ns", "active") } returns listOf(projection("a"))
        every { repo.listProjections(scope, "ns", "removed") } returns listOf(projection("b"))
        every { attempts.findByWorkflow(scope, "ns", "a") } returns listOf(DurableAgentAttempt("one", "case-a", "ns", "a", "s", 1, "Dev"))
        every { attempts.findByWorkflow(scope, "ns", "b") } returns emptyList()
        every { repo.findInstance(scope, "ns", "b") } returns WorkflowInstanceRecord("ns", "b", 1, "removed", null, mapOf("runId" to "parent"), emptyMap())
        every { proxy.getCumulativeUsage(any(), "reader", true) } returns null
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(result.byWorkflow).isEmpty()
        assertThat(result.unavailableWorkflowIds).containsExactly("a", "b")
        assertThat(result.workflowStates.getValue("b").lifecycle).isEqualTo("removed")
        assertThat(result.total.cost).isZero()
    }
}
