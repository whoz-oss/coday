package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.CumulativeUsageDto
import io.whozoss.factory.proxy.CumulativeUsageRead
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

    private val leaf = CumulativeUsageDto(1.0, 0, 1, 1, 0, 0, 0)

    private fun projection(id: String, status: String = "running") = WorkflowProjectionRecord(
        "ns", id, "2", 1, id, status, emptyMap(), null, null, null, null, null, null, "active",
    )

    /** Active workflows, each with [count] attempts on its own cases (`<id>-case-<n>`) under the root `<id>-root`. */
    private fun givenFamilies(sizes: Map<String, Int>) {
        every { repo.listProjections(scope, "ns", "active") } returns sizes.keys.map { projection(it) }
        every { repo.listProjections(scope, "ns", "removed") } returns emptyList()
        for ((id, count) in sizes) {
            every { attempts.findByWorkflow(scope, "ns", id) } returns (1..count).map { index ->
                DurableAgentAttempt("$id-$index", "$id-case-$index", "ns", id, "s", index, "Dev", rootCaseId = "$id-root")
            }
        }
    }

    private fun available(ids: List<String>) = CumulativeUsageRead.Available(leaf.copy(byCaseId = ids.associateWith { leaf }))

    /** Stubs the AgentOS read with [rule] and records every requested id list. */
    private fun stubReads(requested: MutableList<List<String>>, rule: (List<String>) -> CumulativeUsageRead) {
        every { proxy.readCumulativeUsage(any(), "reader", true) } answers {
            val ids = firstArg<List<String>>()
            requested.add(ids)
            rule(ids)
        }
    }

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
        every { proxy.readCumulativeUsage(any(), "reader", true) } returns
            CumulativeUsageRead.Available(a.copy(byCaseId = mapOf("case-a" to a, "case-b" to b)))
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(result.byWorkflow.keys).containsExactly("a", "empty", "b")
        assertThat(result.byWorkflow.getValue("b").removed).isTrue()
        assertThat(result.byWorkflow.getValue("empty").cost).isZero()
        assertThat(result.total.cost).isEqualTo(5.0)
        assertThat(result.total.totalTokens).isEqualTo(300)
        assertThat(result.total.unknownCostCount).isEqualTo(1)
        assertThat(result.workflowStates.getValue("b").lifecycle).isEqualTo("removed")
        verify(exactly = 1) { proxy.readCumulativeUsage(match { it.toSet() == setOf("case-a", "case-b") }, "reader", true) }
        verify(exactly = 0) { proxy.getRunCost(any(), any()) }
    }

    @Test
    fun `chunks independent families without splitting and includes breakdown`() {
        givenFamilies(mapOf("a" to 120, "b" to 90, "c" to 30))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { available(it) }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested.map { it.size }).containsExactly(120, 120)
        assertThat(result.total.cost).isEqualTo(240.0)
        assertThat(result.unavailableWorkflowIds).isEmpty()
        verify(exactly = 2) { proxy.readCumulativeUsage(any(), "reader", true) }
        verify(exactly = 0) { proxy.getRunCost(any(), any()) }
    }

    @Test
    fun `missing breakdown and parent fragments are unavailable with lifecycle preserved`() {
        every { repo.listProjections(scope, "ns", "active") } returns listOf(projection("a"))
        every { repo.listProjections(scope, "ns", "removed") } returns listOf(projection("b"))
        every { attempts.findByWorkflow(scope, "ns", "a") } returns listOf(DurableAgentAttempt("one", "case-a", "ns", "a", "s", 1, "Dev"))
        every { attempts.findByWorkflow(scope, "ns", "b") } returns emptyList()
        every { repo.findInstance(scope, "ns", "b") } returns WorkflowInstanceRecord("ns", "b", 1, "removed", null, mapOf("runId" to "parent"), emptyMap())
        every { proxy.readCumulativeUsage(any(), "reader", true) } returns CumulativeUsageRead.Failed("HTTP_502")
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(result.byWorkflow).isEmpty()
        assertThat(result.unavailableWorkflowIds).containsExactly("a", "b")
        assertThat(result.workflowStates.getValue("b").lifecycle).isEqualTo("removed")
        assertThat(result.total.cost).isZero()
    }

    @Test
    fun `a family rejected with 404 is isolated and the healthy family keeps its cost`() {
        givenFamilies(mapOf("a" to 2, "b" to 3))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { ids -> if (ids.any { it.startsWith("b-") }) CumulativeUsageRead.Rejected(404) else available(ids) }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested).hasSize(3)
        assertThat(result.byWorkflow.keys).containsExactly("a")
        assertThat(result.byWorkflow.getValue("a").cost).isEqualTo(2.0)
        assertThat(result.unavailableWorkflowIds).containsExactly("b")
        assertThat(result.total.cost).isEqualTo(2.0)
        assertThat(result.workflowStates.keys).containsExactly("a", "b")
    }

    @Test
    fun `a family rejected with 403 is isolated too`() {
        givenFamilies(mapOf("a" to 2, "b" to 3))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { ids -> if (ids.any { it.startsWith("b-") }) CumulativeUsageRead.Rejected(403) else available(ids) }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested).hasSize(3)
        assertThat(result.byWorkflow.keys).containsExactly("a")
        assertThat(result.unavailableWorkflowIds).containsExactly("b")
        assertThat(result.total.cost).isEqualTo(2.0)
    }

    @Test
    fun `a family is never split to isolate a failure`() {
        every { repo.listProjections(scope, "ns", "active") } returns listOf(projection("w1"), projection("w2"), projection("c"))
        every { repo.listProjections(scope, "ns", "removed") } returns emptyList()
        every { attempts.findByWorkflow(scope, "ns", "w1") } returns listOf(DurableAgentAttempt("one", "root", "ns", "w1", "s", 1, "Dev", rootCaseId = "r"))
        every { attempts.findByWorkflow(scope, "ns", "w2") } returns listOf(DurableAgentAttempt("two", "sub", "ns", "w2", "s", 1, "Dev", rootCaseId = "r"))
        every { attempts.findByWorkflow(scope, "ns", "c") } returns listOf(DurableAgentAttempt("three", "c-case", "ns", "c", "s", 1, "Dev", rootCaseId = "c-root"))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { ids -> if ("c-case" in ids) CumulativeUsageRead.Rejected(404) else available(ids) }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested).isNotEmpty()
        requested.filter { "root" in it }.forEach { assertThat(it).contains("sub") }
        requested.filter { "sub" in it }.forEach { assertThat(it).contains("root") }
        assertThat(result.byWorkflow.keys).containsExactly("w1", "w2")
        assertThat(result.unavailableWorkflowIds).containsExactly("c")
    }

    @Test
    fun `every family rejected costs 2F-1 calls and fabricates no zero`() {
        givenFamilies(mapOf("a" to 1, "b" to 1, "c" to 1, "d" to 1))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { CumulativeUsageRead.Rejected(404) }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested).hasSize(7)
        assertThat(result.byWorkflow).isEmpty()
        assertThat(result.unavailableWorkflowIds).containsExactly("a", "b", "c", "d")
        assertThat(result.total.cost).isZero()
        assertThat(result.workflowStates.keys).containsExactly("a", "b", "c", "d")
    }

    @Test
    fun `a failure that is not a rejection is not isolated`() {
        givenFamilies(mapOf("a" to 1, "b" to 1, "c" to 1))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { CumulativeUsageRead.Failed("HTTP_503") }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested).hasSize(1)
        assertThat(result.byWorkflow).isEmpty()
        assertThat(result.unavailableWorkflowIds).containsExactly("a", "b", "c")
    }

    @Test
    fun `a missing breakdown entry makes only that family unavailable without a split`() {
        givenFamilies(mapOf("a" to 1, "b" to 1))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { ids -> available(ids.filter { it.startsWith("a-") }) }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested).hasSize(1)
        assertThat(result.byWorkflow.keys).containsExactly("a")
        assertThat(result.unavailableWorkflowIds).containsExactly("b")
        assertThat(result.total.cost).isEqualTo(1.0)
    }

    @Test
    fun `isolation that succeeds nowhere stops isolating the later chunks of the request`() {
        givenFamilies(mapOf("a" to 100, "b" to 90, "c" to 20, "d" to 10))
        val requested = mutableListOf<List<String>>()
        stubReads(requested) { CumulativeUsageRead.Rejected(404) }
        val result = service.usageSummary(scope, "ns", "reader")
        assertThat(requested.map { it.size }).containsExactly(190, 100, 90, 30)
        assertThat(result.byWorkflow).isEmpty()
        assertThat(result.unavailableWorkflowIds).containsExactly("a", "b", "c", "d")
    }
}
