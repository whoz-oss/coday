package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

/** [Case.delegation] on its way to and from the graph: only `false` leaves a property on the node. */
class CaseNodeDelegationUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()

        "a case with delegation stores no property, and reads back true" {
            val node = CaseNode.fromDomain(Case(namespaceId = namespaceId))

            node.delegation shouldBe null
            node.toDomain().delegation shouldBe true
        }

        "a case without delegation is stored and read back as false" {
            val node = CaseNode.fromDomain(Case(namespaceId = namespaceId, delegation = false))

            node.delegation shouldBe false
            node.toDomain().delegation shouldBe false
        }
    })
