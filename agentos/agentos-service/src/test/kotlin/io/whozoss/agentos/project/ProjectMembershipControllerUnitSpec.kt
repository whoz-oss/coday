package io.whozoss.agentos.project

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.project.ProjectGuestInviteRequest
import io.whozoss.agentos.sdk.api.user.UserMembershipRole
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * The membership rules of a project: who can be added, who can be ADMIN, how a guest is invited, and the bounds of the
 * guest search. Authorization is declarative (`@PreAuthorize`) and exercised elsewhere; these specs call the controller
 * directly, so they cover the rules in its body.
 */
class ProjectMembershipControllerUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val projectId = UUID.randomUUID()
        val project = Project(metadata = EntityMetadata(id = projectId), namespaceId = namespaceId, name = "Alpha")

        fun user(name: String) = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = name, email = name)

        val caller = user("caller@example.com")
        val colleague = user("colleague@example.com")
        val stranger = user("stranger@example.com")

        class Fixture {
            val applied = mutableListOf<List<Pair<String, PermissionRelation?>>>()
            val onProject = mutableMapOf<String, PermissionRelation>()
            val projects = mockk<ProjectService> { every { findById(projectId) } returns project }
            val users =
                mockk<UserService> {
                    every { getCurrentUser() } returns caller
                    every { findByIds(any<Collection<UUID>>()) } answers {
                        listOf(caller, colleague, stranger).filter { it.id in firstArg<Collection<UUID>>() }
                    }
                    every { findByExternalId(any()) } answers { listOf(caller, colleague, stranger).firstOrNull { it.externalId == firstArg() } }
                    every { search(any(), any()) } answers { listOf(caller, colleague, stranger) }
                }
            val permissions =
                mockk<PermissionService> {
                    // Everybody but the stranger holds a role on the namespace.
                    every { listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any()) } answers {
                        thirdArg<Collection<String>>().filter { it != stranger.id.toString() }.associateWith { PermissionRelation.MEMBER }
                    }
                    every { listRelationsForUsers(EntityType.PROJECT, projectId.toString(), any()) } answers {
                        onProject.filterKeys { it in thirdArg<Collection<String>>() }
                    }
                    every { applyShareBatch(EntityType.PROJECT, projectId.toString(), any()) } answers {
                        val entries = thirdArg<List<Pair<String, PermissionRelation?>>>()
                        applied += entries
                        entries.forEach { (id, role) -> if (role == null) onProject.remove(id) else onProject[id] = role }
                        entries.map { it.first }
                    }
                    every { listUsersWithPermission(EntityType.PROJECT, projectId.toString(), PermissionRelation.ADMIN) } answers {
                        onProject.filterValues { it == PermissionRelation.ADMIN }.keys.toList()
                    }
                    every { listUsersWithPermission(EntityType.PROJECT, projectId.toString(), PermissionRelation.MEMBER) } answers {
                        onProject.filterValues { it == PermissionRelation.MEMBER }.keys.toList()
                    }
                }
            val controller = ProjectMembershipController(projects, users, permissions)
        }

        fun role(
            user: User,
            role: String?,
        ) = UserMembershipRole(userId = user.id, role = role)

        "a member of the namespace can be added to the project" {
            val f = Fixture()

            val members = f.controller.updateMembers(projectId, listOf(role(colleague, "MEMBER")))

            members.map { it.id } shouldContainExactly listOf(colleague.id)
            f.applied.single() shouldBe listOf(colleague.id.toString() to PermissionRelation.MEMBER)
        }

        "a user with no relation on the namespace cannot be added: 422, and the guest invitation is named" {
            val f = Fixture()

            val refusal = shouldThrow<UnprocessableEntityException> { f.controller.updateMembers(projectId, listOf(role(stranger, "MEMBER"))) }

            refusal.message!!.contains("guest") shouldBe true
            f.applied shouldBe emptyList()
        }

        "a user already on the project keeps their place whatever their relation on the namespace" {
            val f = Fixture()
            f.onProject[stranger.id.toString()] = PermissionRelation.MEMBER

            f.controller.updateMembers(projectId, listOf(role(stranger, null)))

            f.applied.single() shouldBe listOf<Pair<String, PermissionRelation?>>(stranger.id.toString() to null)
        }

        "a guest cannot be made ADMIN: 422" {
            val f = Fixture()
            f.onProject[stranger.id.toString()] = PermissionRelation.MEMBER

            shouldThrow<UnprocessableEntityException> { f.controller.updateMembers(projectId, listOf(role(stranger, "ADMIN"))) }
            f.applied shouldBe emptyList()
        }

        "the entry of the caller is ignored" {
            val f = Fixture()

            f.controller.updateMembers(projectId, listOf(role(caller, null), role(colleague, "ADMIN")))

            f.applied.single() shouldBe listOf(colleague.id.toString() to PermissionRelation.ADMIN)
        }

        "a duplicated user is a 400" {
            val f = Fixture()

            shouldThrow<BadRequestException> {
                f.controller.updateMembers(projectId, listOf(role(colleague, "MEMBER"), role(colleague, "ADMIN")))
            }
        }

        "a guest is invited as MEMBER with the risk acknowledged" {
            val f = Fixture()

            f.controller.inviteGuest(projectId, ProjectGuestInviteRequest(stranger.externalId, acknowledgedRisk = true))

            f.applied.single() shouldBe listOf(stranger.id.toString() to PermissionRelation.MEMBER)
        }

        "inviting a guest without acknowledging the risk is a 400, and nothing is written" {
            val f = Fixture()

            shouldThrow<BadRequestException> { f.controller.inviteGuest(projectId, ProjectGuestInviteRequest(stranger.externalId)) }
            f.applied shouldBe emptyList()
        }

        "inviting a blank id is a 400" {
            val f = Fixture()

            shouldThrow<BadRequestException> {
                f.controller.inviteGuest(projectId, ProjectGuestInviteRequest("   ", acknowledgedRisk = true))
            }
        }

        "inviting an unknown user, or the caller, is a 422" {
            val f = Fixture()

            shouldThrow<UnprocessableEntityException> {
                f.controller.inviteGuest(projectId, ProjectGuestInviteRequest("ghost@example.com", acknowledgedRisk = true))
            }
            shouldThrow<UnprocessableEntityException> {
                f.controller.inviteGuest(projectId, ProjectGuestInviteRequest(caller.externalId, acknowledgedRisk = true))
            }
            f.applied shouldBe emptyList()
        }

        "a user already on the project is left as they are by an invitation: an ADMIN is not downgraded" {
            val f = Fixture()
            f.onProject[stranger.id.toString()] = PermissionRelation.ADMIN

            f.controller.inviteGuest(projectId, ProjectGuestInviteRequest(stranger.externalId, acknowledgedRisk = true))

            f.applied shouldBe emptyList()
        }

        "the guest search needs two characters and looks nothing up before" {
            val f = Fixture()

            f.controller.searchGuestCandidates(projectId, " a ") shouldBe emptyList()

            verify(exactly = 0) { f.users.search(any(), any()) }
        }

        "the guest search offers only the users who would be guests and are not on the project, never the caller" {
            val f = Fixture()

            val candidates = f.controller.searchGuestCandidates(projectId, "example")

            candidates.map { it.id } shouldContainExactly listOf(stranger.id)
        }

        "a user already on the project is no candidate" {
            val f = Fixture()
            f.onProject[stranger.id.toString()] = PermissionRelation.MEMBER

            f.controller.searchGuestCandidates(projectId, "example") shouldBe emptyList()
        }
    })
