package io.whozoss.agentos.devdataset

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentosdev.dataset.DevDataset
import io.whozoss.agentosdev.dataset.DevDatasetException
import io.whozoss.agentosdev.dataset.DevDatasetHealthIndicator
import io.whozoss.agentosdev.dataset.DevDatasetLoader
import io.whozoss.agentosdev.dataset.DevDatasetOutcome
import io.whozoss.agentosdev.dataset.DevDatasetProperties
import org.springframework.boot.health.contributor.Status
import java.nio.file.Files

class DevDatasetUnitSpec :
    StringSpec({
        val repoDir = Files.createTempDirectory("dev-dataset-unit").toFile()
        afterSpec { repoDir.deleteRecursively() }

        fun dataset(
            properties: DevDatasetProperties,
            namespaces: NamespaceService,
            providers: AiProviderService,
            models: AiModelService,
        ) = DevDataset(
            properties = properties,
            namespaceService = namespaces,
            permissionService = mockk(),
            userService = mockk(),
            memoryFileProvisioner = mockk(),
            aiProviderService = providers,
            aiModelService = models,
            bootstrapService = null,
        )

        listOf(
            "missing" to ("" to "is not set (the root of the repository clone)"),
            "blank" to (" \t" to "is not set (the root of the repository clone)"),
            "relative" to ("private-repo/path" to "must be an absolute path"),
            "nonexistent" to (repoDir.resolve("private-repo").path to "is not an existing directory"),
            "invalid" to ("private-repo\u0000path" to "is not a valid path"),
            "regular file" to (repoDir.resolve("private-file").apply { writeText("probe") }.path to "is not an existing directory"),
        ).forEach { (description, input) ->
            "a $description repo path fails readiness safely even without the optional Requesty key" {
                val (path, reason) = input
                DevDataset.repoPathProblem(path) shouldBe reason
                val namespaces = mockk<NamespaceService>()
                val providers = mockk<AiProviderService>()
                val models = mockk<AiModelService>()
                val loader = DevDatasetLoader(dataset(DevDatasetProperties(repoPath = path), namespaces, providers, models))

                loader.onReady()

                loader.outcome shouldBe DevDatasetOutcome.Failed("failed: namespace")
                val health = DevDatasetHealthIndicator(loader).health()
                health.status shouldBe Status.DOWN
                health.details shouldBe mapOf("reason" to "failed: namespace")
                verify { listOf(namespaces, providers, models) wasNot Called }
            }
        }

        "an invalid repo path does not hide a provider failure, and neither failure exposes its input" {
            val namespaces = mockk<NamespaceService>()
            val providers = mockk<AiProviderService>()
            val models = mockk<AiModelService>()
            every { providers.findByTriple(null, null, DevDataset.REQUESTY_NAME) } throws IllegalStateException("private-api-key")
            val dataset =
                dataset(
                    DevDatasetProperties(repoPath = "private-repo\u0000path", requestyApiKey = "private-api-key"),
                    namespaces,
                    providers,
                    models,
                )

            val failure = runCatching { dataset.apply() }.exceptionOrNull().shouldBeInstanceOf<DevDatasetException>()

            failure.pieces shouldBe listOf("namespace", "requesty provider and models")
            failure.message shouldBe "dev dataset pieces failed: namespace, requesty provider and models"
            verify(exactly = 1) { providers.findByTriple(null, null, DevDataset.REQUESTY_NAME) }
            verify { listOf(namespaces, models) wasNot Called }
        }
    })
