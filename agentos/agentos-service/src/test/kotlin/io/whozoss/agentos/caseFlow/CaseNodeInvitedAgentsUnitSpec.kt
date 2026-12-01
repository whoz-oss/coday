package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

/** [Case.invitedAgentNames] on its way to and from the graph: an empty room leaves no property on the node. */
class CaseNodeInvitedAgentsUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()

        "an empty room is not stored on the node, and reads back empty" {
            val node = CaseNode.fromDomain(Case(namespaceId = namespaceId))

            node.invitedAgentNames shouldBe null
            node.toDomain().invitedAgentNames shouldBe emptyList()
        }

        "the invited agents are stored and read back in their order" {
            val node = CaseNode.fromDomain(Case(namespaceId = namespaceId, invitedAgentNames = listOf("qa-architect", "security")))

            node.invitedAgentNames shouldBe listOf("qa-architect", "security")
            node.toDomain().invitedAgentNames shouldBe listOf("qa-architect", "security")
        }

        "a node written before the feature, without the property, reads as an empty room" {
            val legacy = CaseNode.fromDomain(Case(namespaceId = namespaceId)).copy(invitedAgentNames = null)

            legacy.toDomain().invitedAgentNames shouldBe emptyList()
        }
    })
