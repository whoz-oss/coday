package io.whozoss.agentos.agentConfig

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.api.agentConfig.AgentConfigDto
import java.util.UUID

class DelegationModelsUnitSpec : StringSpec({
    "delegation models round trip through DTO and Neo4j node" {
        val input = AgentConfigDto(name = "Delegator", namespaceId = UUID.randomUUID(), modelName = "small", delegationModels = listOf(" small ", " ", "Large"))
        val domain = toDomain(input)
        domain.delegationModels shouldBe listOf("small", "Large")
        toDto(domain).delegationModels shouldBe listOf("small", "Large")
        AgentConfigNode.fromDomain(domain).toDomain().delegationModels shouldBe listOf("small", "Large")
        AgentConfigNode.fromDomain(domain.copy(delegationModels = null)).toDomain().delegationModels shouldBe null
    }
})
