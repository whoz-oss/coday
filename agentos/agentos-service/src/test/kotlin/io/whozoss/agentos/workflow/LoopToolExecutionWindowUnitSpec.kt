package io.whozoss.agentos.workflow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.ClaimedLoopToolRequest
import io.whozoss.agentos.caseEvent.LoopToolRequestRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.scheduledPrompt.ExecutionWindowService
import io.whozoss.agentos.scheduledPrompt.SchedulerProperties
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.time.Clock
import java.time.Instant
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class LoopToolExecutionWindowUnitSpec : StringSpec({
    val leaseMs = LoopToolExecutionProperties().leaseMs

    "claims only within the scheduler window and lets claimed tools finish after it closes" {
        runTest {
            val scheduler = SchedulerProperties(
                windows = listOf("MONDAY 09:00", "MONDAY 10:00", "TUESDAY 09:00", "TUESDAY 10:00"),
                pausedPollDelayMs = 100L,
            )
            val clock = mockk<Clock>()
            every { clock.instant() } returns Instant.parse("2026-11-30T08:59:00Z")
            val case = Case(namespaceId = UUID.randomUUID(), status = CaseStatus.RUNNING)
            val request = ToolRequestEvent(
                namespaceId = case.namespaceId,
                caseId = case.id,
                toolRequestId = "first",
                toolName = "tool",
                args = null,
            )
            val agentId = UUID.randomUUID()
            val claim = ClaimedLoopToolRequest(request, UUID.randomUUID(), agentId, "loop", "lease", false)
            val requests = mockk<LoopToolRequestRepository>()
            every { requests.claimBatch(leaseMs, 1) } returnsMany listOf(listOf(claim), emptyList())
            every { requests.begin(claim) } returns true
            val result = ToolExecutionResult.success("done")
            every { requests.complete(claim, result, any()) } returns null
            val cases = mockk<CaseRepository> { every { findById(case.id) } returns case }
            val events = mockk<CaseEventService> { every { findByParent(case.id) } returns listOf(request) }
            val started = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val tool = mockk<StandardTool<*>>()
            coEvery { tool.executeWithJson(any(), any()) } coAnswers {
                started.complete(Unit)
                finish.await()
                result
            }
            val agent = mockk<AgentLoop> {
                every { id } returns agentId
                every { name } returns "loop"
                every { triggerUserExternalId } returns "trigger"
                every { findTool(request.toolName) } returns tool
            }
            val agents = mockk<AgentService> { coEvery { findAgentByName("loop", any(), any()) } returns agent }
            val executor = LoopToolExecutor(
                loopToolRequestRepository = requests,
                caseRepository = cases,
                caseEventService = events,
                agentService = agents,
                subCaseManager = mockk(),
                properties = LoopToolExecutionProperties(workerCount = 1),
                executionWindowService = ExecutionWindowService(scheduler, clock),
                schedulerProperties = scheduler,
                caseService = mockk(),
                dispatcher = StandardTestDispatcher(testScheduler),
            )
            try {
                executor.start()
                advanceTimeBy(200)
                runCurrent()
                verify(exactly = 0) { requests.claimBatch(any(), any()) }

                every { clock.instant() } returns Instant.parse("2026-11-30T09:00:00Z")
                advanceTimeBy(100)
                runCurrent()
                started.isCompleted shouldBe true
                verify(exactly = 1) { requests.claimBatch(any(), any()) }

                every { clock.instant() } returns Instant.parse("2026-11-30T10:00:00Z")
                finish.complete(Unit)
                runCurrent()
                verify(exactly = 1) { requests.complete(claim, result, any()) }
                verify(exactly = 1) { requests.claimBatch(any(), any()) }

                every { clock.instant() } returns Instant.parse("2026-12-01T09:00:00Z")
                advanceTimeBy(100)
                runCurrent()
                verify(exactly = 2) { requests.claimBatch(any(), any()) }
            } finally {
                executor.stop()
            }
        }
    }
})
