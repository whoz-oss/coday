package io.whozoss.agentos.membership

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/** Unit tests for the guest rules of `MembershipHelper`: [findGuests] and [findGuestAdmins]. */
class MembershipHelperGuestUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()

        fun user(
            externalId: String,
            isAdmin: Boolean = false,
        ) = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = externalId, email = externalId, isAdmin = isAdmin)

        val outsider = user("outsider@example.com")
        val namespaceMember = user("member@example.com")
        val namespaceAdmin = user("admin@example.com")
        val superAdmin = user("root@example.com", isAdmin = true)

        fun permissionService(): PermissionService =
            mockk {
                every { listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any()) } answers {
                    val asked = thirdArg<Collection<String>>()
                    mapOf(
                        namespaceMember.id.toString() to PermissionRelation.MEMBER,
                        namespaceAdmin.id.toString() to PermissionRelation.ADMIN,
                    ).filterKeys { it in asked }
                }
            }

        "findGuests keeps the users with no namespace relation, and neither namespace members nor super-admins" {
            val result =
                findGuests(
                    namespaceId,
                    listOf(outsider, namespaceMember, namespaceAdmin, superAdmin),
                    permissionService(),
                )

            result shouldBe setOf(outsider.id)
        }

        "findGuests looks nothing up for no user, nor for super-admins only" {
            val permissions = permissionService()

            findGuests(namespaceId, emptyList(), permissions) shouldBe emptySet()
            findGuests(namespaceId, listOf(superAdmin), permissions) shouldBe emptySet()

            verify(exactly = 0) { permissions.listRelationsForUsers(any(), any(), any()) }
        }

        "findGuestAdmins names the guests who are given ADMIN, and no one else" {
            val users = mockk<UserService>()
            every { users.findByIds(any<Collection<UUID>>()) } answers {
                listOf(outsider, namespaceMember, superAdmin).filter { it.id in firstArg<Collection<UUID>>() }
            }
            val entries: List<Pair<String, PermissionRelation?>> =
                listOf(
                    outsider.id.toString() to PermissionRelation.ADMIN,
                    namespaceMember.id.toString() to PermissionRelation.ADMIN,
                    superAdmin.id.toString() to PermissionRelation.ADMIN,
                )

            findGuestAdmins(namespaceId, entries, permissionService(), users) shouldBe listOf(outsider.id.toString())
        }

        "findGuestAdmins looks nothing up when no entry is ADMIN" {
            val users = mockk<UserService>()
            val permissions = permissionService()
            val entries: List<Pair<String, PermissionRelation?>> =
                listOf(outsider.id.toString() to PermissionRelation.MEMBER, namespaceMember.id.toString() to null)

            findGuestAdmins(namespaceId, entries, permissions, users) shouldBe emptyList()

            verify(exactly = 0) { users.findByIds(any<Collection<UUID>>()) }
            verify(exactly = 0) { permissions.listRelationsForUsers(any(), any(), any()) }
        }
    })
