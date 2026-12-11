package io.whozoss.agentos.project

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/** What a user may do in a project: read, contribute, administer; and who is a guest. */
class ProjectAccessPolicyUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val projectId = UUID.randomUUID()
        val project = Project(metadata = EntityMetadata(id = projectId), namespaceId = namespaceId, name = "Alpha")

        fun user(
            name: String,
            isAdmin: Boolean = false,
        ) = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = name, email = name, isAdmin = isAdmin)

        val member = user("member")
        val guest = user("guest")
        val outsider = user("outsider")

        /** [member] and [guest] read the project, [member] holds a role on the namespace, [guest] none. */
        fun policy(): ProjectAccessPolicy {
            val permissions = mockk<PermissionService>()
            every { permissions.hasPermission(any(), EntityType.PROJECT, projectId.toString(), Action.READ) } answers {
                firstArg<String>() in setOf(member.id.toString(), guest.id.toString())
            }
            every { permissions.hasPermission(any(), EntityType.PROJECT, projectId.toString(), Action.WRITE) } returns false
            every { permissions.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any()) } answers {
                mapOf(member.id.toString() to PermissionRelation.MEMBER).filterKeys { it in thirdArg<Collection<String>>() }
            }
            val repository = mockk<ProjectRepository>()
            every { repository.findByIds(listOf(projectId)) } returns listOf(project)
            val users = mockk<UserService>()
            every { users.findByIds(any<Collection<UUID>>()) } answers {
                listOf(member, guest, outsider).filter { it.id in firstArg<Collection<UUID>>() }
            }
            return ProjectAccessPolicy(permissions, repository, users)
        }

        "a member reads and contributes" {
            val policy = policy()

            policy.canRead(member.id, projectId) shouldBe true
            policy.canContribute(member.id, projectId) shouldBe true
            policy.isGuest(member.id, projectId) shouldBe false
        }

        "a guest reads, never contributes, and is flagged" {
            val policy = policy()

            policy.canRead(guest.id, projectId) shouldBe true
            policy.canContribute(guest.id, projectId) shouldBe false
            policy.isGuest(guest.id, projectId) shouldBe true
        }

        "somebody with no relation on the project neither reads nor contributes, and is no guest of it" {
            val policy = policy()

            policy.canRead(outsider.id, projectId) shouldBe false
            policy.canContribute(outsider.id, projectId) shouldBe false
            policy.isGuest(outsider.id, projectId) shouldBe false
        }

        "a PUBLIC project exists for every namespace member, with or without a relation or an admin role" {
            val policy = policy()

            policy.canSeeExistence(project, administersNamespace = false, directRelation = null) shouldBe true
            policy.canSeeExistence(project, administersNamespace = true, directRelation = null) shouldBe true
            policy.canSeeExistence(project, administersNamespace = false, directRelation = PermissionRelation.MEMBER) shouldBe true
        }

        "a PRIVATE project does not exist for a namespace member with no relation on it" {
            val private = project.copy(visibility = ProjectVisibility.PRIVATE)

            policy().canSeeExistence(private, administersNamespace = false, directRelation = null) shouldBe false
        }

        "a PRIVATE project exists for its members and admins, guests included" {
            val private = project.copy(visibility = ProjectVisibility.PRIVATE)
            val policy = policy()

            policy.canSeeExistence(private, administersNamespace = false, directRelation = PermissionRelation.MEMBER) shouldBe true
            policy.canSeeExistence(private, administersNamespace = false, directRelation = PermissionRelation.ADMIN) shouldBe true
        }

        "a PRIVATE project exists for those who administer the namespace, with no relation on it" {
            val private = project.copy(visibility = ProjectVisibility.PRIVATE)

            policy().canSeeExistence(private, administersNamespace = true, directRelation = null) shouldBe true
        }

        "administering follows Project WRITE" {
            policy().canAdminister(member.id, projectId) shouldBe false
        }

        "readableProjectIds gives a super-admin every project and looks nothing up for none" {
            val root = user("root", isAdmin = true)
            val permissions = mockk<PermissionService>()
            val users = mockk<UserService>()
            every { users.findByIds(any<Collection<UUID>>()) } returns listOf(root)
            val policy = ProjectAccessPolicy(permissions, mockk(), users)
            val ids = listOf(UUID.randomUUID(), UUID.randomUUID())

            policy.readableProjectIds(root.id, ids) shouldBe ids.toSet()
            policy.readableProjectIds(root.id, emptyList()) shouldBe emptySet()
        }

        "readableProjectIds keeps the ids the permission service lets through" {
            val kept = UUID.randomUUID()
            val dropped = UUID.randomUUID()
            val permissions = mockk<PermissionService>()
            every {
                permissions.filterVisibleIds(member.id.toString(), EntityType.PROJECT, listOf(kept.toString(), dropped.toString()), Action.READ)
            } returns setOf(kept.toString())
            val users = mockk<UserService>()
            every { users.findByIds(any<Collection<UUID>>()) } returns listOf(member)
            val policy = ProjectAccessPolicy(permissions, mockk(), users)

            policy.readableProjectIds(member.id, listOf(kept, dropped)) shouldBe setOf(kept)
        }
    })
