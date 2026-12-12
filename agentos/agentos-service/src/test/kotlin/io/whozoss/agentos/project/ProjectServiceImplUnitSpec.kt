package io.whozoss.agentos.project

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

/** The name and description rules of a project, and its uniqueness in a namespace. */
class ProjectServiceImplUnitSpec :
    StringSpec({
        val namespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "ns")
        val otherNamespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "other")

        fun service(): ProjectServiceImpl {
            val namespaces = mockk<NamespaceService>()
            every { namespaces.findById(any(), any()) } answers {
                listOf(namespace, otherNamespace).firstOrNull { it.id == firstArg<UUID>() }
            }
            return ProjectServiceImpl(InMemoryProjectRepository(), namespaces)
        }

        fun project(
            name: String,
            description: String? = null,
            namespaceId: UUID = namespace.id,
        ) = Project(namespaceId = namespaceId, name = name, description = description)

        "a project is created with its name trimmed" {
            val created = service().create(project("  Alpha  ", "  the first  "))

            created.name shouldBe "Alpha"
            created.description shouldBe "the first"
        }

        "a blank description is dropped" {
            service().create(project("Alpha", "   ")).description shouldBe null
        }

        "a blank name is a 400" {
            shouldThrow<BadRequestException> { service().create(project("   ")) }
        }

        "a name over 100 characters is a 400, and 100 is accepted" {
            val service = service()

            shouldThrow<BadRequestException> { service.create(project("x".repeat(101))) }
            service.create(project("x".repeat(100))).name.length shouldBe 100
        }

        "a description over 1000 characters is a 400" {
            shouldThrow<BadRequestException> { service().create(project("Alpha", "d".repeat(1001))) }
        }

        "a name already used in the namespace is a 409, whatever its case and surrounding spaces" {
            val service = service()
            service.create(project("Alpha"))

            shouldThrow<ConflictException> { service.create(project("alpha")) }
            shouldThrow<ConflictException> { service.create(project("  ALPHA ")) }
        }

        "the 409 of a taken name is generic: it does not name the project, which may be private" {
            val service = service()
            service.create(project("Secret").copy(visibility = ProjectVisibility.PRIVATE))

            val failure = shouldThrow<ConflictException> { service.create(project("secret")) }

            failure.message shouldBe ProjectServiceImpl.NAME_NOT_AVAILABLE_MESSAGE
            failure.message shouldBe "This project name is not available in this namespace"
        }

        "a PRIVATE project keeps its visibility through creation and update" {
            val service = service()
            val created = service.create(project("Alpha").copy(visibility = ProjectVisibility.PRIVATE))

            created.visibility shouldBe ProjectVisibility.PRIVATE
            service.update(created.copy(description = "d")).visibility shouldBe ProjectVisibility.PRIVATE
        }

        "the same name can be used in another namespace" {
            val service = service()
            service.create(project("Alpha"))

            service.create(project("Alpha", namespaceId = otherNamespace.id)).name shouldBe "Alpha"
        }

        "a project in an unknown namespace is a 404" {
            shouldThrow<ResourceNotFoundException> { service().create(project("Alpha", namespaceId = UUID.randomUUID())) }
        }

        "an update may keep its own name, and cannot take another project's" {
            val service = service()
            val alpha = service.create(project("Alpha"))
            service.create(project("Beta"))

            service.update(alpha.copy(name = "ALPHA", description = "renamed")).description shouldBe "renamed"
            shouldThrow<ConflictException> { service.update(alpha.copy(name = "beta")) }
        }

        "the projects of a namespace are sorted by name" {
            val service = service()
            listOf("Charlie", "alpha", "Bravo").forEach { service.create(project(it)) }

            service.findByNamespace(namespace.id).map { it.name } shouldBe listOf("alpha", "Bravo", "Charlie")
        }

        "a new project is not archived" {
            service().create(project("Alpha")).also {
                it.archived shouldBe false
                it.archivedAt shouldBe null
            }
        }

        "archiving records who and when, and unarchiving clears both" {
            val service = service()
            val caller = UUID.randomUUID()
            val created = service.create(project("Alpha"))

            val archived = service.setArchived(created.id, archived = true, callerId = caller)

            archived.archived shouldBe true
            archived.archivedBy shouldBe caller.toString()
            service.findById(created.id)!!.archived shouldBe true

            val restored = service.setArchived(created.id, archived = false, callerId = caller)

            restored.archived shouldBe false
            restored.archivedAt shouldBe null
            restored.archivedBy shouldBe null
            service.findById(created.id)!!.archived shouldBe false
        }

        "archiving an archived project keeps its first date and author" {
            val service = service()
            val first = UUID.randomUUID()
            val created = service.create(project("Alpha"))
            val archived = service.setArchived(created.id, archived = true, callerId = first)

            val again = service.setArchived(created.id, archived = true, callerId = UUID.randomUUID())

            again.archivedAt shouldBe archived.archivedAt
            again.archivedBy shouldBe first.toString()
        }

        "unarchiving a project that is not archived changes nothing" {
            val service = service()
            val created = service.create(project("Alpha"))

            service.setArchived(created.id, archived = false, callerId = UUID.randomUUID()) shouldBe created
        }

        "an archived project keeps its name taken, and an update keeps it archived" {
            val service = service()
            val created = service.create(project("Alpha"))
            val archived = service.setArchived(created.id, archived = true, callerId = UUID.randomUUID())

            shouldThrow<ConflictException> { service.create(project("alpha")) }
            service.update(archived.copy(description = "renamed")).archived shouldBe true
        }

        "archiving a project that does not exist is a 404" {
            shouldThrow<ResourceNotFoundException> {
                service().setArchived(UUID.randomUUID(), archived = true, callerId = UUID.randomUUID())
            }
        }
    })
