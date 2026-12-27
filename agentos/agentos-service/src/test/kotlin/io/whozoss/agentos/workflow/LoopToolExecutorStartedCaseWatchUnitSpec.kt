package io.whozoss.agentos.workflow

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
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
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.scheduledPrompt.ExecutionWindowService
import io.whozoss.agentos.scheduledPrompt.SchedulerProperties
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.UUID

/** A worker that started a case keeps its slot while that case runs its first turn, and only then. */
@OptIn(ExperimentalCoroutinesApi::class)
class LoopToolExecutorStartedCaseWatchUnitSpec : StringSpec({
    val leaseMs = LoopToolExecutionProperties().leaseMs
    val watchMs = 5_000L
    val startedCaseId = UUID.randomUUID()
    val starterOutput = jacksonObjectMapper().valueToTree<com.fasterxml.jackson.databind.JsonNode>(CaseStarterOutput(startedCaseId))

    /** One claimed request on one worker: the second `claimBatch` is only reached once the worker released its slot. */
    class Fixture(
        scheduler: TestCoroutineScheduler,
        toolName: String,
        val result: ToolExecutionResult,
        watchTimeoutMs: Long,
        startedCase: MutableStateFlow<CaseStatus>,
    ) {
        val requests = mockk<LoopToolRequestRepository>()
        val caseService = mockk<CaseService>()
        val executor: LoopToolExecutor
        val completed: ClaimedLoopToolRequest

        init {
            val case = Case(namespaceId = UUID.randomUUID(), status = CaseStatus.RUNNING)
            val request = ToolRequestEvent(
                namespaceId = case.namespaceId,
                caseId = case.id,
                toolRequestId = "first",
                toolName = toolName,
                args = null,
            )
            val agentId = UUID.randomUUID()
            completed = ClaimedLoopToolRequest(request, UUID.randomUUID(), agentId, "loop", "lease", false)
            every { requests.claimBatch(leaseMs, 1) } returnsMany listOf(listOf(completed), emptyList())
            every { requests.begin(completed) } returns true
            every { requests.complete(completed, result, any()) } returns null
            val runtime = mockk<CaseRuntime> { every { statusFlow } returns startedCase }
            every { caseService.findActiveRuntime(startedCaseId) } returns runtime
            val cases = mockk<CaseRepository> { every { findById(case.id) } returns case }
            val events = mockk<CaseEventService> { every { findByParent(case.id) } returns listOf(request) }
            val tool = mockk<StandardTool<*>>()
            coEvery { tool.executeWithJson(any(), any()) } returns result
            val agent = mockk<AgentLoop> {
                every { id } returns agentId
                every { name } returns "loop"
                every { triggerUserExternalId } returns "trigger"
                every { findTool(toolName) } returns tool
            }
            val agents = mockk<AgentService> { coEvery { findAgentByName("loop", any(), any()) } returns agent }
            executor = LoopToolExecutor(
                loopToolRequestRepository = requests,
                caseRepository = cases,
                caseEventService = events,
                agentService = agents,
                subCaseManager = mockk(),
                properties = LoopToolExecutionProperties(workerCount = 1, startedCaseWatchTimeoutMs = watchTimeoutMs),
                executionWindowService = ExecutionWindowService(SchedulerProperties()),
                schedulerProperties = SchedulerProperties(),
                caseService = caseService,
                dispatcher = StandardTestDispatcher(scheduler),
            )
        }

        fun verifyClaimBatches(count: Int) = verify(exactly = count) { requests.claimBatch(any(), any()) }

        fun verifyCompleted() = verify(exactly = 1) { requests.complete(completed, result, any()) }

        fun verifyNoWatch() = verify(exactly = 0) { caseService.findActiveRuntime(any()) }
    }

    fun starterResult() = ToolExecutionResult.success("started", structuredOutput = starterOutput)

    "a worker that started a case keeps its slot until the case hands its first turn back" {
        runTest {
            val startedCase = MutableStateFlow(CaseStatus.RUNNING)
            val f = Fixture(testScheduler, "crm__FreeCaseStarterForUser", starterResult(), watchMs, startedCase)
            try {
                f.executor.start()
                runCurrent()
                // The result is durable at once, the next claim waits for the slot.
                f.verifyCompleted()
                f.verifyClaimBatches(1)
                advanceTimeBy(watchMs - 1)
                runCurrent()
                f.verifyClaimBatches(1)

                startedCase.value = CaseStatus.IDLE
                runCurrent()
                f.verifyClaimBatches(2)
            } finally {
                f.executor.stop()
            }
        }
    }

    "the bare FreeCaseStarter tool is watched too" {
        runTest {
            val startedCase = MutableStateFlow(CaseStatus.RUNNING)
            val f = Fixture(testScheduler, "FreeCaseStarter", starterResult(), watchMs, startedCase)
            try {
                f.executor.start()
                runCurrent()
                f.verifyClaimBatches(1)
                startedCase.value = CaseStatus.ERROR
                runCurrent()
                f.verifyClaimBatches(2)
            } finally {
                f.executor.stop()
            }
        }
    }

    "a started case still running at the watch timeout releases the slot" {
        runTest {
            val f = Fixture(
                testScheduler,
                "FreeCaseStarterForUser",
                starterResult(),
                watchMs,
                MutableStateFlow(CaseStatus.RUNNING),
            )
            try {
                f.executor.start()
                runCurrent()
                f.verifyCompleted()
                advanceTimeBy(watchMs - 1)
                runCurrent()
                f.verifyClaimBatches(1)

                advanceTimeBy(1)
                runCurrent()
                f.verifyClaimBatches(2)
            } finally {
                f.executor.stop()
            }
        }
    }

    "a tool that is not a case starter does not hold the slot" {
        runTest {
            val f = Fixture(
                testScheduler,
                "crm__search",
                ToolExecutionResult.success("found", structuredOutput = starterOutput),
                watchMs,
                MutableStateFlow(CaseStatus.RUNNING),
            )
            try {
                f.executor.start()
                runCurrent()
                f.verifyCompleted()
                f.verifyClaimBatches(2)
                f.verifyNoWatch()
            } finally {
                f.executor.stop()
            }
        }
    }

    "a disabled watch does not hold the slot" {
        runTest {
            val f = Fixture(testScheduler, "FreeCaseStarterForUser", starterResult(), 0, MutableStateFlow(CaseStatus.RUNNING))
            try {
                f.executor.start()
                runCurrent()
                f.verifyCompleted()
                f.verifyClaimBatches(2)
                f.verifyNoWatch()
            } finally {
                f.executor.stop()
            }
        }
    }

    "a failed start does not hold the slot" {
        runTest {
            val f = Fixture(
                testScheduler,
                "FreeCaseStarterForUser",
                ToolExecutionResult.error("refused", errorType = "FORBIDDEN"),
                watchMs,
                MutableStateFlow(CaseStatus.RUNNING),
            )
            try {
                f.executor.start()
                runCurrent()
                f.verifyCompleted()
                f.verifyClaimBatches(2)
                f.verifyNoWatch()
            } finally {
                f.executor.stop()
            }
        }
    }

    "a successful start without a readable case id does not hold the slot" {
        runTest {
            val f = Fixture(
                testScheduler,
                "FreeCaseStarterForUser",
                ToolExecutionResult.success("started"),
                watchMs,
                MutableStateFlow(CaseStatus.RUNNING),
            )
            try {
                f.executor.start()
                runCurrent()
                f.verifyClaimBatches(2)
                f.verifyNoWatch()
            } finally {
                f.executor.stop()
            }
        }
    }
})
