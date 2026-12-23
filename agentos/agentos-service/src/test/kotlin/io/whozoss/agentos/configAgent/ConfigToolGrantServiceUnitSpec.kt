package io.whozoss.agentos.configAgent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.tool.ToolResolverService
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Clock
import java.util.UUID

/** Who gets the config tools: only an agent whose `integrations` names `AGENTOS_CONFIG`. */
class ConfigToolGrantServiceUnitSpec :
    StringSpec({
        val toolResolverService = mockk<ToolResolverService> { every { isToolAllowed(any(), any(), any()) } returns true }

        fun serviceWith(allowAgentDeployment: Boolean) =
            ConfigToolGrantService(
                configReadService = mockk(),
                configNamespaceDiagnosis = mockk(),
                configPlanner = mockk(),
                deploymentPolicy = ConfigAgentDeploymentPolicy(ConfigAgentProperties(allowAgentDeployment)),
                toolResolverService = toolResolverService,
                objectMapper = jacksonObjectMapper(),
                clock = Clock.systemUTC(),
            )

        val service = serviceWith(allowAgentDeployment = false)

        fun granted(integrations: Map<String, List<String>?>?) =
            service
                .grantTools(
                    integrations,
                    agentName = "agent",
                    namespaceId = UUID.randomUUID(),
                    userId = UUID.randomUUID(),
                    caseId = null,
                ).map {
                    it.name
                }

        "an agent without an integrations map, which elsewhere means all integrations, gets no config tool" {
            granted(null).shouldBeEmpty()
        }

        "an agent gets them only by naming AGENTOS_CONFIG, and an empty list opts out" {
            granted(mapOf("JIRA" to null)).shouldBeEmpty()
            granted(mapOf(ConfigAgentIntegration.TYPE to emptyList())).shouldBeEmpty()
            granted(mapOf(ConfigAgentIntegration.TYPE to null)) shouldContainExactlyInAnyOrder
                listOf(ConfigAgentIntegration.READ_TOOL_NAME, ConfigAgentIntegration.PROPOSE_TOOL_NAME)
        }

        fun proposeDescription(allowAgentDeployment: Boolean) =
            serviceWith(allowAgentDeployment)
                .grantTools(
                    mapOf(ConfigAgentIntegration.TYPE to null),
                    agentName = "agent",
                    namespaceId = UUID.randomUUID(),
                    userId = UUID.randomUUID(),
                    caseId = null,
                ).single { it.name == ConfigAgentIntegration.PROPOSE_TOOL_NAME }
                .description

        "the granted propose tool tells the agent that deployment is reserved to the admin when the platform does not allow it" {
            proposeDescription(allowAgentDeployment = false) shouldContain "reserved to the namespace admin"
            proposeDescription(allowAgentDeployment = true) shouldNotContain "reserved to the namespace admin"
        }
    })
