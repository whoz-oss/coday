package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class CaseLaunchWatchUnitSpec : StringSpec({
    val caseId = UUID.randomUUID()
    val timeout = Duration.ofSeconds(10)

    fun serviceWith(status: MutableStateFlow<CaseStatus>): CaseService {
        val runtime = mockk<CaseRuntime> { every { statusFlow } returns status }
        return mockk { every { findActiveRuntime(caseId) } returns runtime }
    }

    "without an active runtime, the persisted status is reported" {
        runTest {
            val service =
                mockk<CaseService> {
                    every { findActiveRuntime(caseId) } returns null
                    every { findById(caseId) } returns Case(namespaceId = UUID.randomUUID(), status = CaseStatus.KILLED)
                }
            service.awaitLaunch(caseId, timeout) shouldBe LaunchOutcome.HandedBack(CaseStatus.KILLED)
        }
    }

    "without an active runtime nor a persisted case, no status is reported" {
        runTest {
            val service =
                mockk<CaseService> {
                    every { findActiveRuntime(caseId) } returns null
                    every { findById(caseId) } returns null
                }
            service.awaitLaunch(caseId, timeout) shouldBe LaunchOutcome.HandedBack(null)
        }
    }

    "a case already IDLE is handed back at once" {
        runTest {
            serviceWith(MutableStateFlow(CaseStatus.IDLE)).awaitLaunch(caseId, timeout) shouldBe
                LaunchOutcome.HandedBack(CaseStatus.IDLE)
            currentTime shouldBe 0
        }
    }

    "a case already in ERROR is handed back at once" {
        runTest {
            serviceWith(MutableStateFlow(CaseStatus.ERROR)).awaitLaunch(caseId, timeout) shouldBe
                LaunchOutcome.HandedBack(CaseStatus.ERROR)
            currentTime shouldBe 0
        }
    }

    "a case that turns IDLE before the timeout is handed back then" {
        runTest {
            val status = MutableStateFlow(CaseStatus.RUNNING)
            val outcome = async { serviceWith(status).awaitLaunch(caseId, timeout) }
            advanceTimeBy(3_000)
            runCurrent()
            outcome.isCompleted shouldBe false
            status.value = CaseStatus.IDLE
            runCurrent()
            outcome.await() shouldBe LaunchOutcome.HandedBack(CaseStatus.IDLE)
            currentTime shouldBe 3_000
        }
    }

    "a case still RUNNING at the timeout is reported as still running" {
        runTest {
            val outcome = async { serviceWith(MutableStateFlow(CaseStatus.RUNNING)).awaitLaunch(caseId, timeout) }
            advanceTimeBy(9_999)
            runCurrent()
            outcome.isCompleted shouldBe false
            advanceTimeBy(1)
            runCurrent()
            outcome.await() shouldBe LaunchOutcome.StillRunning
            currentTime shouldBe 10_000
        }
    }
})
