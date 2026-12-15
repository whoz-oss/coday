package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.proxy.CumulativeUsageDto
import io.whozoss.factory.proxy.RunCostDto
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class WorkflowRealCostMetricsTest {
    private val scope = TenantScope("org", "ws")
    private val repository = mockk<WorkflowRepository>()
    private val evidence = mockk<WorkflowEvidenceRepository>()
    private val interactions = mockk<HumanInteractionRepository>()
    private val attempts = mockk<DurableAgentAttemptService>()
    private val proxy = mockk<AgentOsProxyClient>()
    private val service = WorkflowService(repository, evidence, interactions, mockk<WorkflowSseHub>(relaxed = true),
        agentOsProxyClient = proxy, durableAgentAttemptService = attempts)

    private fun prepare(usage: CumulativeUsageDto?, instance: Map<String, Any?> = mapOf("controllerExecution" to mapOf("caseId" to "parent"))) {
        every { repository.findInstance(scope, "ns", "wf") } returns WorkflowInstanceRecord(
            namespaceId = "ns", workflowId = "wf", revision = 1, status = "active", creationCommandHash = null,
            instance = instance, projection = emptyMap(),
        )
        every { repository.listTransitionTimestamps(scope, "ns", "wf") } returns emptyList()
        every { evidence.list(scope, "ns", "wf", null) } returns emptyList()
        every { interactions.list(scope, "ns", "wf", false) } returns emptyList()
        val first = DurableAgentAttempt("one", "child", "ns", "wf", "step", 1, "Dev")
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns listOf(first, first.copy(attemptId = "retry", attemptNumber = 2))
        every { proxy.getRunCost(any(), "reader") } answers {
            RunCostDto(firstArg(), 999.0, 99, 10.0, true, true, 0)
        }
        every { proxy.getCumulativeUsage(listOf("child"), "reader") } returns usage
    }

    @Test
    fun `usage union is the workflow-owned attempt cases and never the shared controller case`() {
        // The controller case is a shared Run root here: counting its tree would add every sibling fragment.
        prepare(CumulativeUsageDto(12.5, 2, 100, 60, 20, 15, 5))
        val metrics = service.metrics(scope, "ns", "wf", "self", "reader")
        assertThat(metrics).doesNotContainKey("caseCosts")
        verify(exactly = 1) { proxy.getCumulativeUsage(listOf("child"), "reader", false) }
        verify(exactly = 0) { proxy.getCumulativeUsage(match { "parent" in it }, any()) }
    }

    @Test
    fun `detail opts into one cumulative read and maps the case breakdown without changing realCost`() {
        val leaf = CumulativeUsageDto(12.5, 2, 100, 60, 20, 15, 5, 10)
        prepare(leaf)
        every { proxy.getCumulativeUsage(listOf("child"), "reader", true) } returns leaf.copy(byCaseId = mapOf("child" to leaf))
        val overview = service.metrics(scope, "ns", "wf", "self", "reader")
        val detail = service.metrics(scope, "ns", "wf", "self", "reader", includeCaseCosts = true)
        assertThat(detail["realCost"]).isEqualTo(overview["realCost"])
        assertThat(detail["caseCosts"]).isEqualTo(mapOf("child" to mapOf<String, Any>(
            "cost" to 12.5, "unknownCostCount" to 2L, "totalTokens" to 100L, "inputTokens" to 60L,
            "outputTokens" to 20L, "cacheReadTokens" to 15L, "cacheWriteTokens" to 5L, "liveTokens" to 10L,
        )))
        verify(exactly = 1) { proxy.getCumulativeUsage(listOf("child"), "reader", true) }
    }

    @Test
    fun `detail distinguishes unavailable breakdowns from workflows with no case`() {
        prepare(null)
        every { proxy.getCumulativeUsage(listOf("child"), "reader", true) } returns null
        assertThat(service.metrics(scope, "ns", "wf", "self", "reader", true)).containsEntry("caseCosts", null)
        prepare(null, mapOf("runId" to "run-1"))
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns emptyList()
        assertThat(service.metrics(scope, "ns", "wf", "self", "reader", true)).containsEntry("caseCosts", null)
        prepare(null, emptyMap())
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns emptyList()
        assertThat(service.metrics(scope, "ns", "wf", "self", "reader", true)["caseCosts"]).isEqualTo(emptyMap<String, Any>())
        verify(exactly = 1) { proxy.getCumulativeUsage(any(), any(), true) }
    }

    @Test
    fun `a sub-case retry adds its case to the lifetime usage query`() {
        val usage = CumulativeUsageDto(12.5, 2, 100, 60, 20, 15, 5)
        prepare(usage)
        val first = DurableAgentAttempt("one", "root", "ns", "wf", "step", 1, "Dev", rootCaseId = "root")
        val next = first.copy(attemptId = "retry", caseId = "sub-case", parentCaseId = "root", attemptNumber = 2)
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns listOf(first, next)
        every { proxy.getCumulativeUsage(match { it.size == 2 && it.toSet() == setOf("root", "sub-case") }, "reader") } returns usage

        val cost = service.metrics(scope, "ns", "wf", "self", "reader")["realCost"] as Map<*, *>

        assertThat(cost["cost"]).isEqualTo(12.5)
        verify(exactly = 1) { proxy.getCumulativeUsage(match { it.size == 2 && it.toSet() == setOf("root", "sub-case") }, "reader") }
    }

    @Test
    fun `a parent Run fragment without attempts reports unavailable instead of its shared root case`() {
        prepare(null, mapOf("runId" to "run-1", "controllerExecution" to mapOf("caseId" to "shared-root")))
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns emptyList()
        val cost = service.metrics(scope, "ns", "wf", "self", "reader")["realCost"] as Map<*, *>
        assertThat(cost["totalTokens"]).isNull()
        verify(exactly = 0) { proxy.getCumulativeUsage(any(), any()) }
    }

    @Test
    fun `a standalone workflow without attempts falls back to its own controller case`() {
        prepare(CumulativeUsageDto(1.0, 0, 10, 6, 4, 0, 0))
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns emptyList()
        every { proxy.getCumulativeUsage(listOf("parent"), "reader") } returns CumulativeUsageDto(1.0, 0, 10, 6, 4, 0, 0)
        val cost = service.metrics(scope, "ns", "wf", "self", "reader")["realCost"] as Map<*, *>
        assertThat(cost["totalTokens"]).isEqualTo(10L)
    }

    @Test
    fun `cost and every token counter use one lifetime union including retries and never budget sums`() {
        prepare(CumulativeUsageDto(12.5, 2, 100, 60, 20, 15, 5))
        val cost = service.metrics(scope, "ns", "wf", "self", "reader")["realCost"] as Map<*, *>
        assertThat(cost["cost"]).isEqualTo(12.5)
        assertThat(cost["unknownCostCount"]).isEqualTo(2L)
        assertThat(cost["totalTokens"]).isEqualTo(100L)
        assertThat(cost["inputTokens"]).isEqualTo(60L)
        assertThat(cost["outputTokens"]).isEqualTo(20L)
        assertThat(cost["cacheReadTokens"]).isEqualTo(15L)
        assertThat(cost["cacheWriteTokens"]).isEqualTo(5L)
        assertThat(cost["paused"]).isEqualTo(true)
        verify(exactly = 1) { proxy.getCumulativeUsage(listOf("child"), "reader") }
    }

    @Test
    fun `a waiting workflow with no attempt and no controller case reports zero usage instead of unavailable`() {
        // Nothing has been spawned yet: the true usage is zero, and AgentOS must not be asked about it.
        prepare(null, emptyMap())
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns emptyList()
        val cost = service.metrics(scope, "ns", "wf", "self", "reader")["realCost"] as Map<*, *>
        assertThat(cost["cost"]).isEqualTo(0.0)
        for (field in listOf("unknownCostCount", "liveTokens", "totalTokens", "inputTokens", "outputTokens", "cacheReadTokens", "cacheWriteTokens")) {
            assertThat(cost[field]).describedAs(field).isEqualTo(0L)
        }
        verify(exactly = 0) { proxy.getCumulativeUsage(any(), any()) }
    }

    @Test
    fun `a code-only workflow whose only attempt has a blank case reports zero usage without an AgentOS call`() {
        // A durable attempt exists but carries no case id: no usage case is resolvable, so the true usage is zero.
        prepare(null, emptyMap())
        every { attempts.findByWorkflow(scope, "ns", "wf") } returns listOf(DurableAgentAttempt("one", "", "ns", "wf", "step", 1, "Dev"))
        val cost = service.metrics(scope, "ns", "wf", "self", "reader")["realCost"] as Map<*, *>
        assertThat(cost["cost"]).isEqualTo(0.0)
        assertThat(cost["totalTokens"]).isEqualTo(0L)
        verify(exactly = 0) { proxy.getCumulativeUsage(any(), any()) }
    }

    @Test
    fun `missing cumulative endpoint never falls back to budget-window cost or fake zero tokens`() {
        prepare(null)
        val cost = service.metrics(scope, "ns", "wf", "self", "reader")["realCost"] as Map<*, *>
        for (field in listOf("cost", "unknownCostCount", "totalTokens", "inputTokens", "outputTokens", "cacheReadTokens", "cacheWriteTokens")) {
            assertThat(cost[field]).describedAs(field).isNull()
        }
    }
}
