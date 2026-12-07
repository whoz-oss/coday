package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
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
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * Unit tests for [SharedCaseInfoResolver]: who shared a case, whether the caller is a guest of it, and the namespace
 * name when the caller may read the namespace. No Spring context: the three services are mocks.
 */
class SharedCaseInfoResolverUnitSpec :
    StringSpec({
        val permissionService = mockk<PermissionService>()
        val userService = mockk<UserService>()
        val namespaceService = mockk<NamespaceService>()
        val resolver = SharedCaseInfoResolver(permissionService, userService, namespaceService)

        fun user(
            firstname: String,
            isAdmin: Boolean = false,
        ) = User(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            externalId = "$firstname@example.com",
            email = "$firstname@example.com",
            firstname = firstname,
            lastname = "Doe",
            isAdmin = isAdmin,
        )

        val caller = user("Carol")
        val alice = user("Alice")
        val bob = user("Bob")
        val finance = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Finance")
        val legal = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Legal")

        fun sharedCase(
            namespace: Namespace,
            createdBy: User?,
        ) = Case(
            metadata = EntityMetadata(id = UUID.randomUUID(), createdBy = createdBy?.id?.toString()),
            namespaceId = namespace.id,
        )

        /** The caller holds [relation] on [namespace], or nothing. */
        fun callerOnNamespace(
            namespace: Namespace,
            relation: PermissionRelation?,
        ) {
            every {
                permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespace.id.toString(), listOf(caller.id.toString()))
            } returns (relation?.let { mapOf(caller.id.toString() to it) } ?: emptyMap())
            every {
                permissionService.hasPermission(caller.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), Action.READ)
            } returns (relation != null)
        }

        beforeTest {
            io.mockk.clearAllMocks()
            every { userService.findByIds(any(), any()) } answers { listOf(alice, bob).filter { it.id in firstArg<Collection<UUID>>() } }
            every { namespaceService.findByIds(any(), any()) } answers {
                listOf(finance, legal).filter { it.id in firstArg<Collection<UUID>>() }
            }
        }

        "sharedBy is the display name of the creator of the case" {
            val case = sharedCase(finance, createdBy = alice)
            callerOnNamespace(finance, PermissionRelation.MEMBER)

            resolver.resolve(caller, listOf(case)).getValue(case.id).sharedBy shouldBe "Alice Doe"
        }

        "a legacy case without creator is shared by its first ADMIN who is not the caller" {
            val case = sharedCase(finance, createdBy = null)
            callerOnNamespace(finance, null)
            every { permissionService.listUsersWithPermission(EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN) } returns
                listOf(caller.id.toString(), bob.id.toString(), alice.id.toString())

            resolver.resolve(caller, listOf(case)).getValue(case.id).sharedBy shouldBe "Bob Doe"
        }

        "a legacy case with nobody else to name has no sharedBy" {
            val case = sharedCase(finance, createdBy = null)
            callerOnNamespace(finance, null)
            every { permissionService.listUsersWithPermission(EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN) } returns
                listOf(caller.id.toString())

            resolver.resolve(caller, listOf(case)).getValue(case.id).sharedBy shouldBe null
        }

        "a case with a recorded creator never looks its ADMINs up" {
            val case = sharedCase(finance, createdBy = alice)
            callerOnNamespace(finance, PermissionRelation.MEMBER)

            resolver.resolve(caller, listOf(case))

            verify(exactly = 0) { permissionService.listUsersWithPermission(any(), any(), any()) }
        }

        "a caller without any role on the namespace is a guest and does not see its name" {
            val case = sharedCase(finance, createdBy = alice)
            callerOnNamespace(finance, null)

            val info = resolver.resolve(caller, listOf(case)).getValue(case.id)

            info.guest shouldBe true
            info.namespaceName shouldBe null
        }

        "a namespace member is not a guest and sees the name of the namespace" {
            val case = sharedCase(finance, createdBy = alice)
            callerOnNamespace(finance, PermissionRelation.MEMBER)

            val info = resolver.resolve(caller, listOf(case)).getValue(case.id)

            info.guest shouldBe false
            info.namespaceName shouldBe "Finance"
        }

        "a super-admin is never a guest of a case" {
            val admin = user("Root", isAdmin = true)
            val case = sharedCase(finance, createdBy = alice)
            every {
                permissionService.hasPermission(admin.id.toString(), EntityType.NAMESPACE, finance.id.toString(), Action.READ)
            } returns true

            val info = resolver.resolve(admin, listOf(case)).getValue(case.id)

            info.guest shouldBe false
            info.namespaceName shouldBe "Finance"
        }

        "each namespace is decided on its own: guest of one, member of another" {
            val inFinance = sharedCase(finance, createdBy = alice)
            val inLegal = sharedCase(legal, createdBy = bob)
            callerOnNamespace(finance, null)
            callerOnNamespace(legal, PermissionRelation.ADMIN)

            val info = resolver.resolve(caller, listOf(inFinance, inLegal))

            info.getValue(inFinance.id).guest shouldBe true
            info.getValue(inFinance.id).namespaceName shouldBe null
            info.getValue(inLegal.id).guest shouldBe false
            info.getValue(inLegal.id).namespaceName shouldBe "Legal"
        }

        "the sharers are resolved with a single user lookup, and the namespaces with a single namespace lookup" {
            val first = sharedCase(finance, createdBy = alice)
            val second = sharedCase(finance, createdBy = bob)
            val third = sharedCase(legal, createdBy = alice)
            callerOnNamespace(finance, PermissionRelation.MEMBER)
            callerOnNamespace(legal, PermissionRelation.MEMBER)

            resolver.resolve(caller, listOf(first, second, third))

            verify(exactly = 1) { userService.findByIds(any(), any()) }
            verify(exactly = 1) { namespaceService.findByIds(any(), any()) }
            verify(exactly = 1) {
                permissionService.listRelationsForUsers(EntityType.NAMESPACE, finance.id.toString(), any())
            }
        }

        "no case, no lookup" {
            resolver.resolve(caller, emptyList()) shouldBe emptyMap()

            verify(exactly = 0) { userService.findByIds(any(), any()) }
            verify(exactly = 0) { namespaceService.findByIds(any(), any()) }
        }
    })
