package io.whozoss.agentos.project

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.project.ProjectCreateRequest
import io.whozoss.agentos.sdk.api.project.ProjectUpdateRequest
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.time.Instant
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
            val activity = mutableMapOf<UUID, Instant>()
            val cases =
                mockk<CaseService> {
                    every { lastModifiedByProject(any()) } answers {
                        val asked = firstArg<Collection<UUID>>()
                        activity.filterKeys { it in asked }
                    }
                }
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
            val policy =
                mockk<ProjectAccessPolicy>(relaxed = true) {
                    // The visibility rule is pure: the real one decides, the rest of the policy stays relaxed.
                    every { canSeeExistence(any(), any(), any()) } answers {
                        ProjectAccessPolicy(mockk(), mockk(), mockk()).canSeeExistence(firstArg(), secondArg(), thirdArg())
                    }
                }
            val controller = ProjectController(projects, policy, namespaces, users, permissions, cases)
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

        "an update with no visibility keeps the current one" {
            val f = Fixture()
            val project = f.projects.create(Project(namespaceId = namespace.id, name = "Alpha", visibility = ProjectVisibility.PRIVATE))

            val updated = f.controller.update(project.id, ProjectUpdateRequest("Alpha", "new", null))

            updated.visibility shouldBe ProjectVisibility.PRIVATE
            f.projects.findById(project.id)!!.visibility shouldBe ProjectVisibility.PRIVATE
        }

        "an update can switch a project to PRIVATE and back to PUBLIC" {
            val f = Fixture()
            val project = f.projects.create(Project(namespaceId = namespace.id, name = "Alpha"))

            f.controller.update(project.id, ProjectUpdateRequest("Alpha", null, ProjectVisibility.PRIVATE)).visibility shouldBe
                ProjectVisibility.PRIVATE
            f.controller.update(project.id, ProjectUpdateRequest("Alpha", null, ProjectVisibility.PUBLIC)).visibility shouldBe
                ProjectVisibility.PUBLIC
        }

        "creating with PRIVATE stores PRIVATE" {
            val f = Fixture()

            val created = f.controller.create(ProjectCreateRequest(namespace.id, "Secret", null, ProjectVisibility.PRIVATE))

            created.visibility shouldBe ProjectVisibility.PRIVATE
            f.projects.findById(created.id)!!.visibility shouldBe ProjectVisibility.PRIVATE
        }

        "creating without a visibility gives PUBLIC" {
            val f = Fixture()

            val created = f.controller.create(ProjectCreateRequest(namespace.id, "Open"))

            created.visibility shouldBe ProjectVisibility.PUBLIC
            f.projects.findById(created.id)!!.visibility shouldBe ProjectVisibility.PUBLIC
        }

        "creating a project with the name of a private one is a 409 with the generic message" {
            val f = Fixture()
            f.projects.create(Project(namespaceId = namespace.id, name = "Secret", visibility = ProjectVisibility.PRIVATE))

            val failure = runCatching { f.controller.create(ProjectCreateRequest(namespace.id, "secret")) }.exceptionOrNull()

            (failure is ConflictException) shouldBe true
            failure!!.message shouldBe "This project name is not available in this namespace"
        }

        "the listing hides a private project from a namespace member outside it, and still shows a public one" {
            val f = Fixture()
            f.projects.create(Project(namespaceId = namespace.id, name = "Open"))
            f.projects.create(Project(namespaceId = namespace.id, name = "Secret", visibility = ProjectVisibility.PRIVATE))

            val items = f.controller.listByNamespace(namespace.id)

            items.map { it.name } shouldContainExactly listOf("Open")
            items.single().visibility shouldBe ProjectVisibility.PUBLIC
        }

        "the listing shows a private project to its member, with its visibility" {
            val f = Fixture()
            val secret = f.projects.create(Project(namespaceId = namespace.id, name = "Secret", visibility = ProjectVisibility.PRIVATE))
            f.projects.create(Project(namespaceId = namespace.id, name = "Hidden", visibility = ProjectVisibility.PRIVATE))
            f.repository.relations[caller.id] = mutableMapOf(secret.id to PermissionRelation.MEMBER)

            val items = f.controller.listByNamespace(namespace.id)

            items.single().also {
                it.id shouldBe secret.id
                it.visibility shouldBe ProjectVisibility.PRIVATE
                it.accessible shouldBe true
            }
        }

        "the listing shows every private project to a namespace administrator or a super-admin, who both hold namespace WRITE" {
            val f = Fixture()
            f.administersNamespace = true
            f.projects.create(Project(namespaceId = namespace.id, name = "Open"))
            f.projects.create(Project(namespaceId = namespace.id, name = "Secret", visibility = ProjectVisibility.PRIVATE))

            f.controller.listByNamespace(namespace.id).map { it.name } shouldContainExactly listOf("Open", "Secret")
        }

        "mine lists a private project the caller is a guest of, with its visibility" {
            val f = Fixture()
            val secret = f.projects.create(Project(namespaceId = namespace.id, name = "Secret", visibility = ProjectVisibility.PRIVATE))
            f.repository.relations[caller.id] = mutableMapOf(secret.id to PermissionRelation.MEMBER)

            f.controller.listMine().single().also {
                it.id shouldBe secret.id
                it.visibility shouldBe ProjectVisibility.PRIVATE
            }
        }

        "the listing gives the last activity of a project the caller reads, and none for a locked one" {
            val f = Fixture()
            val mine = f.projects.create(Project(namespaceId = namespace.id, name = "Mine"))
            val empty = f.projects.create(Project(namespaceId = namespace.id, name = "Empty"))
            val theirs = f.projects.create(Project(namespaceId = namespace.id, name = "Theirs"))
            f.repository.relations[caller.id] = mutableMapOf(mine.id to PermissionRelation.MEMBER, empty.id to PermissionRelation.MEMBER)
            val last = Instant.parse("2026-12-10T10:00:00Z")
            f.activity[mine.id] = last
            f.activity[theirs.id] = Instant.parse("2026-12-11T10:00:00Z")

            val items = f.controller.listByNamespace(namespace.id).associateBy { it.id }

            items.getValue(mine.id).lastActivityAt shouldBe last
            items.getValue(empty.id).lastActivityAt shouldBe null
            // The caller is not a member of this one: the date of its cases says something about its content.
            items.getValue(theirs.id).lastActivityAt shouldBe null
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
