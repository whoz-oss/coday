package io.whozoss.agentos.project

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import java.util.UUID

/** The mapping of the stored visibility of a project: null is PUBLIC (no migration), an unknown value fails closed. */
class ProjectNodeUnitSpec :
    StringSpec({
        fun node(visibility: String?) =
            ProjectNode(
                id = UUID.randomUUID().toString(),
                namespaceId = UUID.randomUUID().toString(),
                name = "Alpha",
                nameKey = "alpha",
                visibility = visibility,
            )

        "a project stored before the field existed (null) is PUBLIC" {
            node(null).toDomain().visibility shouldBe ProjectVisibility.PUBLIC
        }

        "a stored PUBLIC or PRIVATE is read as such" {
            node("PUBLIC").toDomain().visibility shouldBe ProjectVisibility.PUBLIC
            node("PRIVATE").toDomain().visibility shouldBe ProjectVisibility.PRIVATE
        }

        "a value this version does not know fails closed to PRIVATE" {
            node("INTERNAL").toDomain().visibility shouldBe ProjectVisibility.PRIVATE
            node("").toDomain().visibility shouldBe ProjectVisibility.PRIVATE
        }

        "the visibility survives the round trip through the node" {
            val project = Project(namespaceId = UUID.randomUUID(), name = "Secret", visibility = ProjectVisibility.PRIVATE)

            val node = ProjectNode.fromDomain(project)

            node.visibility shouldBe "PRIVATE"
            node.toDomain().visibility shouldBe ProjectVisibility.PRIVATE
        }
    })
