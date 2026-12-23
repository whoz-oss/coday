package io.whozoss.agentos.devdataset

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentosdev.dataset.DevDatasetHealthIndicator
import io.whozoss.agentosdev.dataset.DevDatasetLoader
import io.whozoss.agentosdev.dataset.DevDatasetOutcome
import org.springframework.boot.health.contributor.Status

/**
 * The dataset in `/management/health`: a stack is only ready once it is applied, and a failure is visible as DOWN with its
 * reason (which `dev-stack` reads to stop waiting).
 */
class DevDatasetHealthIndicatorUnitSpec :
    StringSpec({
        fun healthOf(outcome: DevDatasetOutcome) =
            DevDatasetHealthIndicator(mockk<DevDatasetLoader> { every { this@mockk.outcome } returns outcome }).health()

        "is OUT_OF_SERVICE until the dataset is applied, so the health is not 2xx and the stack is not ready" {
            healthOf(DevDatasetOutcome.NotRun).status shouldBe Status.OUT_OF_SERVICE
        }

        "is UP once the dataset is applied" {
            healthOf(DevDatasetOutcome.Applied).status shouldBe Status.UP
        }

        "is DOWN with the reason, and nothing else, when the dataset failed" {
            val health = healthOf(DevDatasetOutcome.Failed("failed: namespace"))

            health.status shouldBe Status.DOWN
            health.details shouldBe mapOf("reason" to "failed: namespace")
        }
    })
