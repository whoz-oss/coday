package io.whozoss.agentos.devdataset

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentosdev.dataset.DevDataset
import io.whozoss.agentosdev.dataset.DevDatasetException
import io.whozoss.agentosdev.dataset.DevDatasetLoader
import io.whozoss.agentosdev.dataset.DevDatasetOutcome

/** What the loader keeps of the dataset, for the readiness check of step 3 of #2292. */
class DevDatasetLoaderUnitSpec :
    StringSpec({
        "the outcome is NotRun until the application is ready" {
            DevDatasetLoader(mockk(relaxed = true)).outcome shouldBe DevDatasetOutcome.NotRun
        }

        "a dataset that applies is kept as Applied, applied once and synchronously" {
            val dataset = mockk<DevDataset>(relaxed = true)
            val loader = DevDatasetLoader(dataset)

            loader.onReady()

            loader.outcome shouldBe DevDatasetOutcome.Applied
            verify(exactly = 1) { dataset.apply() }
        }

        "a failure does not escape, and is kept as Failed without the message of the exception" {
            val dataset = mockk<DevDataset>()
            every { dataset.apply() } throws IllegalStateException("the store refused apiKey=dummy-not-a-key")
            val loader = DevDatasetLoader(dataset)

            loader.onReady()

            val failed = loader.outcome.shouldBeInstanceOf<DevDatasetOutcome.Failed>()
            failed.reason shouldNotContain "dummy-not-a-key"
            failed.reason.contains("IllegalStateException") shouldBe true
        }

        "a failure of pieces is kept as Failed naming them, nothing else" {
            val dataset = mockk<DevDataset>()
            every { dataset.apply() } throws DevDatasetException(listOf("namespace"))
            val loader = DevDatasetLoader(dataset)

            loader.onReady()

            loader.outcome shouldBe DevDatasetOutcome.Failed("failed: namespace")
        }
    })
