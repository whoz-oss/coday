package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

class EffectiveAgentSettingsResolverSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val providerId = UUID.randomUUID()

        fun config(
            name: String,
            modelName: String?,
            inNamespace: Boolean = true,
        ) = AgentConfig(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            namespaceId = namespaceId.takeIf { inNamespace },
            name = name,
            modelName = modelName,
        )

        fun model(
            apiName: String,
            alias: String?,
        ) = AiModel(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            aiProviderId = providerId,
            apiModelName = apiName,
            alias = alias,
        )

        fun provider(apiType: AiApiType) =
            AiProvider(metadata = EntityMetadata(id = providerId), name = "provider", apiType = apiType)

        class Fixture {
            val agents: AgentService = mockk()
            val configs: AgentConfigService = mockk()
            val defaults: DefaultAgentResolver = mockk()
            val models: AgentModelResolver = mockk()
            val resolver = EffectiveAgentSettingsResolver(agents, configs, defaults, models)

            fun deployed(
                searched: String,
                vararg found: AgentConfig,
            ) {
                every {
                    configs.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, userId, searched.lowercase())
                } returns found.toList()
            }

            fun resolvesTo(
                agentModelName: String?,
                resolved: ResolvedModel?,
                caseModel: String? = null,
                caseEffort: ReasoningEffort? = null,
            ) {
                every {
                    models.resolve(agentModelName, namespaceId, userId, caseModel, caseEffort, null, any())
                } returns resolved
            }
        }

        "the default agent answers when no name is given" {
            val f = Fixture()
            every { f.defaults.resolve(namespaceId, userId) } returns DefaultAgentResolution("Arch", true, "Archay")
            f.deployed("Archay", config("Archay", "BIG"))
            f.resolvesTo("BIG", ResolvedModel(model("claude-opus", "BIG"), provider(AiApiType.Anthropic)))

            val settings = f.resolver.resolve(namespaceId, userId, null, null, null)

            settings.agentName shouldBe "Archay"
            settings.modelAlias shouldBe "BIG"
            settings.apiModelName shouldBe "claude-opus"
            verify(exactly = 0) { f.agents.resolveAgentName(any(), any(), any()) }
        }

        "a blank name is read as no name" {
            val f = Fixture()
            every { f.defaults.resolve(namespaceId, userId) } returns DefaultAgentResolution(null, false, null)

            f.resolver.resolve(namespaceId, userId, "  ", null, null) shouldBe EffectiveAgentSettings()
        }

        "a typed name is resolved as a prefix like a mention" {
            val f = Fixture()
            every { f.agents.resolveAgentName("Sw", namespaceId, userId) } returns "Sway"
            f.deployed("Sway", config("Sway", "SMALL"))
            f.resolvesTo("SMALL", ResolvedModel(model("gpt-small", "SMALL"), provider(AiApiType.OpenAI)))

            val settings = f.resolver.resolve(namespaceId, userId, "Sw", null, null)

            settings.agentName shouldBe "Sway"
            settings.apiModelName shouldBe "gpt-small"
            verify(exactly = 0) { f.defaults.resolve(any(), any()) }
        }

        "an unknown name resolves nothing" {
            val f = Fixture()
            every { f.agents.resolveAgentName("Nobody", namespaceId, userId) } returns null

            f.resolver.resolve(namespaceId, userId, "Nobody", null, null) shouldBe EffectiveAgentSettings()
        }

        "the namespace config shadows the platform config of the same name" {
            val f = Fixture()
            every { f.agents.resolveAgentName("Archay", namespaceId, userId) } returns "Archay"
            f.deployed("Archay", config("Archay", "PLATFORM", inNamespace = false), config("Archay", "NAMESPACE"))
            f.resolvesTo("NAMESPACE", ResolvedModel(model("ns-api", "NAMESPACE"), provider(AiApiType.OpenAI)))

            f.resolver.resolve(namespaceId, userId, "Archay", null, null).apiModelName shouldBe "ns-api"
            verify(exactly = 0) { f.models.resolve("PLATFORM", any(), any(), any(), any(), any(), any()) }
        }

        "only the agent name is answered when several configs of one level match" {
            val f = Fixture()
            every { f.agents.resolveAgentName("Archay", namespaceId, userId) } returns "Archay"
            f.deployed("Archay", config("Archay", "A"), config("Archay", "B"))

            f.resolver.resolve(namespaceId, userId, "Archay", null, null) shouldBe EffectiveAgentSettings(agentName = "Archay")
        }

        "only the agent name is answered when no model resolves" {
            val f = Fixture()
            every { f.agents.resolveAgentName("Archay", namespaceId, userId) } returns "Archay"
            f.deployed("Archay", config("Archay", "GONE"))
            f.resolvesTo("GONE", null)

            f.resolver.resolve(namespaceId, userId, "Archay", null, null) shouldBe EffectiveAgentSettings(agentName = "Archay")
        }

        "the case choices are handed to the model resolver and every field is mapped" {
            val f = Fixture()
            every { f.agents.resolveAgentName("Qwen", namespaceId, userId) } returns "Qwen"
            f.deployed("Qwen", config("Qwen", "SMALL"))
            f.resolvesTo(
                agentModelName = "SMALL",
                resolved =
                    ResolvedModel(
                        model("qwen3", "CASE").copy(reasoningEffort = ReasoningEffort.MAX),
                        provider(AiApiType.Ollama),
                    ),
                caseModel = "CASE",
                caseEffort = ReasoningEffort.MAX,
            )

            f.resolver.resolve(namespaceId, userId, "Qwen", "CASE", ReasoningEffort.MAX) shouldBe
                EffectiveAgentSettings(
                    agentName = "Qwen",
                    modelAlias = "CASE",
                    apiModelName = "qwen3",
                    reasoningEffort = ReasoningEffort.HIGH,
                    requestedReasoningEffort = ReasoningEffort.MAX,
                    effortApplies = true,
                )
        }

        "an Anthropic model does not take an effort" {
            val f = Fixture()
            every { f.agents.resolveAgentName("Archay", namespaceId, userId) } returns "Archay"
            f.deployed("Archay", config("Archay", null))
            f.resolvesTo(null, ResolvedModel(model("claude-opus", null), provider(AiApiType.Anthropic)))

            val settings = f.resolver.resolve(namespaceId, userId, "Archay", null, null)

            settings.modelAlias shouldBe null
            settings.effortApplies shouldBe false
            settings.reasoningEffort shouldBe null
        }
    })
