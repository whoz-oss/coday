package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

class AgentModelResolverSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val providerId = UUID.randomUUID()

        fun model(
            apiName: String,
            alias: String? = null,
            effort: ReasoningEffort? = null,
        ) = AiModel(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            aiProviderId = providerId,
            namespaceId = namespaceId,
            apiModelName = apiName,
            alias = alias,
            reasoningEffort = effort,
        )

        fun provider(apiType: AiApiType = AiApiType.OpenAI) =
            AiProvider(
                metadata = EntityMetadata(id = providerId),
                namespaceId = namespaceId,
                name = "provider",
                apiType = apiType,
            )

        class Fixture(
            val models: AiModelService = mockk(),
            val providers: AiProviderService = mockk(),
        ) {
            val resolver = AgentModelResolver(models, providers)

            fun withProvider(served: AiProvider = provider()): Fixture {
                every { providers.getById(providerId) } returns served
                every { providers.resolveProvider(namespaceId, userId, served.name) } returns served
                return this
            }
        }

        // -- model: case model, then the agent's, then the namespace default --

        "the case model wins over the agent's own model" {
            val f = Fixture().withProvider()
            val caseModel = model("case-api", "CASE")
            every { f.models.findAiModel(namespaceId, "CASE") } returns caseModel

            val resolved = f.resolver.resolve("AGENT", namespaceId, userId, "CASE", null)

            resolved?.model shouldBe caseModel
            verify(exactly = 0) { f.models.findAiModel(namespaceId, "AGENT") }
        }

        "a case model that no longer resolves falls back to the agent's own model" {
            val f = Fixture().withProvider()
            val agentModel = model("agent-api", "AGENT")
            every { f.models.findAiModel(namespaceId, "GONE") } returns null
            every { f.models.findAiModel(namespaceId, "AGENT") } returns agentModel

            f.resolver.resolve("AGENT", namespaceId, userId, "GONE", null)?.model shouldBe agentModel
        }

        "the agent's model is used when the case has none" {
            val f = Fixture().withProvider()
            val agentModel = model("agent-api", "AGENT")
            every { f.models.findAiModel(namespaceId, "AGENT") } returns agentModel

            f.resolver.resolve("AGENT", namespaceId, userId, null, null)?.model shouldBe agentModel
        }

        "the namespace default model is used when the agent names none" {
            val f = Fixture().withProvider()
            val defaultModel = model("default-api", "default")
            every { f.models.findAiModel(namespaceId) } returns defaultModel

            f.resolver.resolve(null, namespaceId, userId, null, null)?.model shouldBe defaultModel
        }

        "the namespace default model is used when the case model is gone and the agent names none" {
            val f = Fixture().withProvider()
            val defaultModel = model("default-api", "default")
            every { f.models.findAiModel(namespaceId, "GONE") } returns null
            every { f.models.findAiModel(namespaceId) } returns defaultModel

            f.resolver.resolve(null, namespaceId, userId, "GONE", null)?.model shouldBe defaultModel
        }

        "nothing resolves when no model matches at any step" {
            val f = Fixture()
            every { f.models.findAiModel(namespaceId, "AGENT") } returns null
            every { f.models.findAiModel(namespaceId) } returns null

            f.resolver.resolve("AGENT", namespaceId, userId, null, null) shouldBe null
        }

        // -- provider --

        "the provider is read by id without a user" {
            val expectedProvider = provider()
            val f = Fixture().withProvider(expectedProvider)
            every { f.models.findAiModel(namespaceId) } returns model("default-api")

            val resolved = f.resolver.resolve(null, namespaceId, null, null, null)

            resolved?.provider shouldBe expectedProvider
            verify(exactly = 0) { f.providers.resolveProvider(any(), any(), any()) }
        }

        "the provider is folded for the user when one is known" {
            val f = Fixture()
            val base = provider()
            val overlaid = base.copy(apiType = AiApiType.Ollama)
            every { f.providers.getById(providerId) } returns base
            every { f.providers.resolveProvider(namespaceId, userId, "provider") } returns overlaid
            every { f.models.findAiModel(namespaceId) } returns model("default-api")

            f.resolver.resolve(null, namespaceId, userId, null, null)?.provider shouldBe overlaid
        }

        // -- effort --

        "the case effort replaces the model's" {
            val f = Fixture().withProvider()
            every { f.models.findAiModel(namespaceId) } returns model("default-api", effort = ReasoningEffort.LOW)

            val resolved = f.resolver.resolve(null, namespaceId, userId, null, ReasoningEffort.XHIGH)

            resolved?.requestedReasoningEffort shouldBe ReasoningEffort.XHIGH
            resolved?.sentReasoningEffort shouldBe ReasoningEffort.XHIGH
        }

        "the model's effort is kept when the case has none" {
            val f = Fixture().withProvider()
            every { f.models.findAiModel(namespaceId) } returns model("default-api", effort = ReasoningEffort.LOW)

            f.resolver.resolve(null, namespaceId, userId, null, null)?.requestedReasoningEffort shouldBe ReasoningEffort.LOW
        }

        "no effort is asked when neither the case nor the model has one" {
            val f = Fixture().withProvider()
            every { f.models.findAiModel(namespaceId) } returns model("default-api")

            val resolved = f.resolver.resolve(null, namespaceId, userId, null, null)

            resolved?.requestedReasoningEffort shouldBe null
            resolved?.sentReasoningEffort shouldBe null
            resolved?.effortApplies shouldBe true
        }

        listOf(AiApiType.Anthropic, AiApiType.Gemini).forEach { apiType ->
            "$apiType takes no effort: nothing is sent and it does not apply" {
                val f = Fixture().withProvider(provider(apiType))
                every { f.models.findAiModel(namespaceId) } returns model("default-api")

                val resolved = f.resolver.resolve(null, namespaceId, userId, null, ReasoningEffort.HIGH)

                resolved?.requestedReasoningEffort shouldBe ReasoningEffort.HIGH
                resolved?.sentReasoningEffort shouldBe null
                resolved?.effortApplies shouldBe false
            }
        }

        listOf(AiApiType.Ollama, AiApiType.vLLM).forEach { apiType ->
            "$apiType receives MAX clamped to HIGH" {
                val f = Fixture().withProvider(provider(apiType))
                every { f.models.findAiModel(namespaceId) } returns model("default-api")

                val resolved = f.resolver.resolve(null, namespaceId, userId, null, ReasoningEffort.MAX)

                resolved?.requestedReasoningEffort shouldBe ReasoningEffort.MAX
                resolved?.sentReasoningEffort shouldBe ReasoningEffort.HIGH
                resolved?.effortApplies shouldBe true
            }
        }

        "OpenAI receives the effort verbatim" {
            val f = Fixture().withProvider(provider(AiApiType.OpenAI))
            every { f.models.findAiModel(namespaceId) } returns model("default-api")

            f.resolver.resolve(null, namespaceId, userId, null, ReasoningEffort.MAX)?.sentReasoningEffort shouldBe
                ReasoningEffort.MAX
        }
    })
