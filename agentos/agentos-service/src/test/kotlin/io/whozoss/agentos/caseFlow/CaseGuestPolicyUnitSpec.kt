package io.whozoss.agentos.caseFlow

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

/** Unit tests for [CaseGuestPolicy]: a guest holds no relation on the namespace of the case and is no super-admin. */
class CaseGuestPolicyUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "u@example.com", email = "u@example.com")

        class Fixture(
            val caseExists: Boolean = true,
            val userExists: Boolean = true,
            namespaceRole: PermissionRelation? = null,
            isSuperAdmin: Boolean = false,
        ) {
            val permissionService = mockk<PermissionService>()
            val policy: CaseGuestPolicy

            init {
                val caseRepository = mockk<CaseRepository>()
                every { caseRepository.findByIds(listOf(caseId)) } returns
                    if (caseExists) listOf(Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)) else emptyList()
                val userService = mockk<UserService>()
                every { userService.findByIds(listOf(user.id)) } returns
                    if (userExists) listOf(user.copy(isAdmin = isSuperAdmin)) else emptyList()
                every { permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any()) } returns
                    listOfNotNull(namespaceRole?.let { user.id.toString() to it }).toMap()
                policy = CaseGuestPolicy(caseRepository, permissionService, userService)
            }
        }

        "a user with no relation on the namespace is a guest" {
            Fixture().policy.isGuest(user.id, caseId) shouldBe true
        }

        "a namespace MEMBER or ADMIN is not a guest" {
            Fixture(namespaceRole = PermissionRelation.MEMBER).policy.isGuest(user.id, caseId) shouldBe false
            Fixture(namespaceRole = PermissionRelation.ADMIN).policy.isGuest(user.id, caseId) shouldBe false
        }

        "a super-admin is never a guest, and costs no namespace lookup" {
            val f = Fixture(isSuperAdmin = true)

            f.policy.isGuest(user.id, caseId) shouldBe false

            verify(exactly = 0) { f.permissionService.listRelationsForUsers(any(), any(), any()) }
        }

        "an unknown case or user is not a guest" {
            Fixture(caseExists = false).policy.isGuest(user.id, caseId) shouldBe false
            Fixture(userExists = false).policy.isGuest(user.id, caseId) shouldBe false
        }
    })
