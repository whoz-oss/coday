package io.whozoss.agentos.project

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.project.ProjectCreateRequest
import io.whozoss.agentos.sdk.api.project.ProjectUpdateRequest
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * The listing, creation and update rules of [ProjectController], called directly: the `@PreAuthorize` gates are
 * declarative and exercised by the permission specs.
 */
class ProjectControllerUnitSpec :
    StringSpec({
        val namespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Acme")
        val caller = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "caller", email = "caller")

        class Fixture {
            val repository = InMemoryProjectRepository()
            val namespaces =
                mockk<NamespaceService> {
                    every { findById(any(), any()) } answers { namespace.takeIf { it.id == firstArg<UUID>() } }
                    every { findByIds(any<Collection<UUID>>(), any()) } returns listOf(namespace)
                }
            val projects = ProjectServiceImpl(repository, namespaces)
            val users = mockk<UserService> { every { getCurrentUser() } returns caller }
            val granted = mutableListOf<Triple<EntityType, String, PermissionRelation>>()
            var administersNamespace = false
            val permissions =
                mockk<PermissionService> {
                    every { grantPermission(caller.id.toString(), any(), any(), any()) } answers {
                        granted += Triple(secondArg<EntityType>(), thirdArg<String>(), arg<PermissionRelation>(3))
                    }
                    every { hasPermission(caller.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), Action.WRITE) } answers {
                        administersNamespace
                    }
                    every { listRelationsForUsers(EntityType.NAMESPACE, namespace.id.toString(), any()) } returns emptyMap()
                }
            val policy = mockk<ProjectAccessPolicy>(relaxed = true)
            val controller = ProjectController(projects, policy, namespaces, users, permissions)
        }

        "creating a project makes the creator its ADMIN" {
            val f = Fixture()

            val created = f.controller.create(ProjectCreateRequest(namespace.id, "Alpha", "the first"))

            created.name shouldBe "Alpha"
            f.granted.single() shouldBe Triple(EntityType.PROJECT, created.id.toString(), PermissionRelation.ADMIN)
        }

        "when the creator cannot be made ADMIN, the project is removed again and the failure is rethrown" {
            val f = Fixture()
            every { f.permissions.grantPermission(any(), any(), any(), any()) } throws IllegalStateException("Neo4j unavailable")

            val failure = runCatching { f.controller.create(ProjectCreateRequest(namespace.id, "Alpha")) }.exceptionOrNull()

            (failure is IllegalStateException) shouldBe true
            f.projects.findByNamespace(namespace.id) shouldBe emptyList()
        }

        "the listing shows every project of the namespace, with the caller's own role and whether it is accessible" {
            val f = Fixture()
            val mine = f.projects.create(Project(namespaceId = namespace.id, name = "Mine"))
            val theirs = f.projects.create(Project(namespaceId = namespace.id, name = "Theirs"))
            f.repository.relations[caller.id] = mutableMapOf(mine.id to PermissionRelation.MEMBER)

            val items = f.controller.listByNamespace(namespace.id)

            items.map { it.name } shouldContainExactly listOf("Mine", "Theirs")
            items.first { it.id == mine.id }.also {
                it.role shouldBe "MEMBER"
                it.accessible shouldBe true
            }
            items.first { it.id == theirs.id }.also {
                it.role shouldBe null
                it.accessible shouldBe false
            }
        }

        "a namespace administrator sees every project as ADMIN and accessible" {
            val f = Fixture()
            f.administersNamespace = true
            f.projects.create(Project(namespaceId = namespace.id, name = "Theirs"))

            f.controller.listByNamespace(namespace.id).single().also {
                it.role shouldBe "ADMIN"
                it.accessible shouldBe true
            }
        }

        "mine lists the projects the caller holds a direct relation on, with the namespace name" {
            val f = Fixture()
            val mine = f.projects.create(Project(namespaceId = namespace.id, name = "Mine"))
            f.projects.create(Project(namespaceId = namespace.id, name = "Theirs"))
            f.repository.relations[caller.id] = mutableMapOf(mine.id to PermissionRelation.ADMIN)

            val items = f.controller.listMine()

            items.single().also {
                it.id shouldBe mine.id
                it.namespaceName shouldBe "Acme"
                it.role shouldBe "ADMIN"
            }
        }

        "an update changes the name and the description" {
            val f = Fixture()
            val project = f.projects.create(Project(namespaceId = namespace.id, name = "Alpha"))

            val updated = f.controller.update(project.id, ProjectUpdateRequest("Alpha 2", "new"))

            updated.name shouldBe "Alpha 2"
            updated.description shouldBe "new"
            verify(exactly = 0) { f.permissions.grantPermission(any(), any(), any(), any()) }
        }
    })
