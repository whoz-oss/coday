package io.whozoss.agentos.namespace

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.user.UserMembershipRole
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

class NamespacePermissionServiceImplSpec : StringSpec({

    val namespaceService = mockk<NamespaceService>()
    val userService = mockk<UserService>()
    val permissionService = mockk<PermissionService>()
    val service = NamespacePermissionServiceImpl(namespaceService, userService, permissionService)

    val namespaceId = UUID.randomUUID()
    val userId = UUID.randomUUID()

    val user = User(
        metadata = EntityMetadata(id = userId),
        externalId = "user@example.com",
        email = "user@example.com",
        isAdmin = false,
    )
    val namespace = Namespace(
        metadata = EntityMetadata(id = namespaceId),
        name = "engineering",
        externalId = "ns-ext-engineering",
    )

    /** The user's direct relations, as the sync reads them: [readIds] holds every id, [adminIds] the admin ones. */
    fun stubCurrentRoles(
        adminIds: List<String> = emptyList(),
        readIds: List<String> = emptyList(),
        maintainerIds: List<String> = emptyList(),
    ) {
        every { permissionService.listRelationsForUser(userId.toString(), EntityType.NAMESPACE) } returns
            (readIds.associateWith { PermissionRelation.MEMBER } +
                maintainerIds.associateWith { PermissionRelation.MAINTAINER } +
                adminIds.associateWith { PermissionRelation.ADMIN })
    }

    beforeTest {
        clearAllMocks()
        // The members listing and the admin guard also ask for the Maintainers, empty unless a test says otherwise.
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, any(), PermissionRelation.MAINTAINER)
        } returns emptyList()
    }

    // -------------------------------------------------------------------------
    // Guard: unknown user
    // -------------------------------------------------------------------------

    "syncUserRoles throws 404 when user external id is unknown" {
        every { userService.findByExternalId("unknown") } returns null

        shouldThrow<ResourceNotFoundException> {
            service.syncUserRoles(SyncUserRolesRequest("unknown", emptyList()))
        }
        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
    }

    // -------------------------------------------------------------------------
    // Unknown namespace external id — skip behaviour
    // -------------------------------------------------------------------------

    "syncUserRoles silently skips a fully unknown namespace external id" {
        every { userService.findByExternalId(user.externalId) } returns user
        every { namespaceService.findByExternalIds(listOf("unknown-ns")) } returns emptyList()
        stubCurrentRoles()

        service.syncUserRoles(
            SyncUserRolesRequest(user.externalId, listOf(NamespaceRoleEntry("unknown-ns", "ADMIN"))),
        )

        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    "syncUserRoles processes known namespaces and skips unknown ones in the same request" {
        every { userService.findByExternalId(user.externalId) } returns user
        every {
            namespaceService.findByExternalIds(match { it.containsAll(listOf(namespace.externalId!!, "ghost-ns")) })
        } returns listOf(namespace) // ghost-ns not found
        stubCurrentRoles()
        every { permissionService.grantPermission(any(), any(), any(), any()) } just Runs

        service.syncUserRoles(
            SyncUserRolesRequest(
                user.externalId,
                listOf(
                    NamespaceRoleEntry(namespace.externalId!!, "ADMIN"),
                    NamespaceRoleEntry("ghost-ns", "MEMBER"),
                ),
            ),
        )

        // known namespace is processed normally
        verify(exactly = 1) {
            permissionService.grantPermission(
                userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN,
            )
        }
        // ghost-ns produces no side-effects
        verify(exactly = 1) { permissionService.grantPermission(any(), any(), any(), any()) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    // -------------------------------------------------------------------------
    // Empty assignments
    // -------------------------------------------------------------------------

    "syncUserRoles with empty assignments and no current relations is a no-op" {
        every { userService.findByExternalId(user.externalId) } returns user
        stubCurrentRoles()

        service.syncUserRoles(SyncUserRolesRequest(user.externalId, emptyList()))

        verify(exactly = 0) { namespaceService.findByExternalIds(any()) }
        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    "syncUserRoles with empty assignments revokes all current relations" {
        val otherNsId = UUID.randomUUID()
        every { userService.findByExternalId(user.externalId) } returns user
        stubCurrentRoles(
            adminIds = listOf(namespaceId.toString()),
            readIds = listOf(namespaceId.toString(), otherNsId.toString()),
        )
        every { permissionService.revokePermission(any(), any(), any(), any()) } just Runs

        service.syncUserRoles(SyncUserRolesRequest(user.externalId, emptyList()))

        verify(exactly = 1) { permissionService.revokePermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN) }
        verify(exactly = 1) { permissionService.revokePermission(userId.toString(), EntityType.NAMESPACE, otherNsId.toString(), PermissionRelation.MEMBER) }
        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
    }

    // -------------------------------------------------------------------------
    // Role delta
    // -------------------------------------------------------------------------

    "syncUserRoles grants ADMIN when user has no current relation" {
        every { userService.findByExternalId(user.externalId) } returns user
        every { namespaceService.findByExternalIds(listOf(namespace.externalId!!)) } returns listOf(namespace)
        stubCurrentRoles()
        every { permissionService.grantPermission(any(), any(), any(), any()) } just Runs

        service.syncUserRoles(
            SyncUserRolesRequest(user.externalId, listOf(NamespaceRoleEntry(namespace.externalId!!, "ADMIN"))),
        )

        verify(exactly = 1) { permissionService.grantPermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    "syncUserRoles is a no-op when ADMIN role is already correct" {
        every { userService.findByExternalId(user.externalId) } returns user
        every { namespaceService.findByExternalIds(listOf(namespace.externalId!!)) } returns listOf(namespace)
        stubCurrentRoles(
            adminIds = listOf(namespaceId.toString()),
            readIds = listOf(namespaceId.toString()),
        )

        service.syncUserRoles(
            SyncUserRolesRequest(user.externalId, listOf(NamespaceRoleEntry(namespace.externalId!!, "ADMIN"))),
        )

        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    // -------------------------------------------------------------------------
    // Maintainer rows of the sync table
    // -------------------------------------------------------------------------

    fun syncWith(current: PermissionRelation?, target: String?) {
        every { userService.findByExternalId(user.externalId) } returns user
        every { namespaceService.findByExternalIds(listOf(namespace.externalId!!)) } returns listOf(namespace)
        every { permissionService.grantPermission(any(), any(), any(), any()) } just Runs
        every { permissionService.revokePermission(any(), any(), any(), any()) } just Runs
        val id = namespaceId.toString()
        stubCurrentRoles(
            adminIds = listOfNotNull(id.takeIf { current == PermissionRelation.ADMIN }),
            readIds = listOfNotNull(id.takeIf { current == PermissionRelation.MEMBER }),
            maintainerIds = listOfNotNull(id.takeIf { current == PermissionRelation.MAINTAINER }),
        )
        val entries = target?.let { listOf(NamespaceRoleEntry(namespace.externalId!!, it)) }.orEmpty()
        service.syncUserRoles(SyncUserRolesRequest(user.externalId, entries))
    }

    fun granted(relation: PermissionRelation) =
        verify(exactly = 1) { permissionService.grantPermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), relation) }

    fun revoked(relation: PermissionRelation) =
        verify(exactly = 1) { permissionService.revokePermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), relation) }

    fun untouched() {
        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    "sync: MAINTAINER on a user with no role grants exactly Maintainer" {
        syncWith(current = null, target = "MAINTAINER")
        granted(PermissionRelation.MAINTAINER)
    }

    "sync: MAINTAINER is a no-op on a Maintainer" {
        syncWith(current = PermissionRelation.MAINTAINER, target = "MAINTAINER")
        untouched()
    }

    "sync: ADMIN promotes a Maintainer through the swapping grant" {
        syncWith(current = PermissionRelation.MAINTAINER, target = "ADMIN")
        granted(PermissionRelation.ADMIN)
    }

    "sync: MEMBER is a no-op on a Maintainer, which sync can never demote" {
        syncWith(current = PermissionRelation.MAINTAINER, target = "MEMBER")
        untouched()
    }

    "sync: omitting the namespace revokes a Maintainer" {
        syncWith(current = PermissionRelation.MAINTAINER, target = null)
        revoked(PermissionRelation.MAINTAINER)
    }

    // -------------------------------------------------------------------------
    // Removal of unlisted namespaces
    // -------------------------------------------------------------------------

    "syncUserRoles revokes ADMIN on namespace not in request" {
        val unlistedId = UUID.randomUUID()
        every { userService.findByExternalId(user.externalId) } returns user
        every { namespaceService.findByExternalIds(listOf(namespace.externalId!!)) } returns listOf(namespace)
        stubCurrentRoles(
            adminIds = listOf(namespaceId.toString(), unlistedId.toString()),
            readIds = listOf(namespaceId.toString(), unlistedId.toString()),
        )
        every { permissionService.revokePermission(any(), any(), any(), any()) } just Runs

        service.syncUserRoles(
            SyncUserRolesRequest(user.externalId, listOf(NamespaceRoleEntry(namespace.externalId!!, "ADMIN"))),
        )

        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
        verify(exactly = 0) { permissionService.revokePermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), any()) }
        verify(exactly = 1) { permissionService.revokePermission(userId.toString(), EntityType.NAMESPACE, unlistedId.toString(), PermissionRelation.ADMIN) }
    }

    "syncUserRoles revokes MEMBER on namespace not in request" {
        val unlistedId = UUID.randomUUID()
        every { userService.findByExternalId(user.externalId) } returns user
        every { namespaceService.findByExternalIds(listOf(namespace.externalId!!)) } returns listOf(namespace)
        stubCurrentRoles(
            adminIds = listOf(namespaceId.toString()),
            readIds = listOf(namespaceId.toString(), unlistedId.toString()),
        )
        every { permissionService.revokePermission(any(), any(), any(), any()) } just Runs

        service.syncUserRoles(
            SyncUserRolesRequest(user.externalId, listOf(NamespaceRoleEntry(namespace.externalId!!, "ADMIN"))),
        )

        verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
        verify(exactly = 1) { permissionService.revokePermission(userId.toString(), EntityType.NAMESPACE, unlistedId.toString(), PermissionRelation.MEMBER) }
    }

    // -------------------------------------------------------------------------
    // Multiple assignments
    // -------------------------------------------------------------------------

    "syncUserRoles handles multiple assignments in one batch call" {
        val ns2ExternalId = "ns-ext-2"
        val ns2Id = UUID.randomUUID()
        val ns2 = Namespace(metadata = EntityMetadata(id = ns2Id), name = "frontend", externalId = ns2ExternalId)
        every { userService.findByExternalId(user.externalId) } returns user
        every {
            namespaceService.findByExternalIds(match { it.containsAll(listOf(namespace.externalId!!, ns2ExternalId)) })
        } returns listOf(namespace, ns2)
        stubCurrentRoles()
        every { permissionService.grantPermission(any(), any(), any(), any()) } just Runs

        service.syncUserRoles(
            SyncUserRolesRequest(
                user.externalId,
                listOf(
                    NamespaceRoleEntry(namespace.externalId!!, "ADMIN"),
                    NamespaceRoleEntry(ns2ExternalId, "MEMBER"),
                ),
            ),
        )

        verify(exactly = 1) { namespaceService.findByExternalIds(any()) }
        verify(exactly = 1) { permissionService.grantPermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN) }
        verify(exactly = 1) { permissionService.grantPermission(userId.toString(), EntityType.NAMESPACE, ns2Id.toString(), PermissionRelation.MEMBER) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    // -------------------------------------------------------------------------
    // updateMembers
    // -------------------------------------------------------------------------

    "updateMembers throws 404 when namespace does not exist" {
        every { namespaceService.getById(namespaceId) } throws ResourceNotFoundException("Namespace not found: $namespaceId")

        shouldThrow<ResourceNotFoundException> {
            service.updateMembers(namespaceId, emptyList(), callerIsSuperAdmin = true)
        }
    }

    // Duplicate userId is enforced by @NoDuplicateUserIds at the controller level — not tested here.

    "updateMembers throws 422 when removing a userId not currently on the namespace" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns emptyMap()

        shouldThrow<UnprocessableEntityException> {
            service.updateMembers(
                namespaceId,
                listOf(UserMembershipRole(userId, null)),
                callerIsSuperAdmin = true,
            )
        }
    }

    "updateMembers throws AccessDenied when a non-super-admin caller adds a genuinely new user" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns emptyMap()

        shouldThrow<org.springframework.security.access.AccessDeniedException> {
            service.updateMembers(
                namespaceId,
                listOf(UserMembershipRole(userId, "MEMBER")),
                callerIsSuperAdmin = false,
            )
        }
        verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
    }

    "updateMembers throws 422 when a new user's userId is unknown" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns emptyMap()
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns emptyList()
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.MEMBER)
        } returns emptyList()
        every { userService.findByIds(listOf(userId)) } returns emptyList()

        shouldThrow<UnprocessableEntityException> {
            service.updateMembers(
                namespaceId,
                listOf(UserMembershipRole(userId, "MEMBER")),
                callerIsSuperAdmin = true,
            )
        }
        verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
    }

    "updateMembers grants MEMBER to a new user when the caller is super-admin" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns emptyMap()
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns emptyList()
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.MEMBER)
        } returns emptyList()
        every { userService.findByIds(any()) } returns listOf(user)
        every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(userId.toString())

        service.updateMembers(
            namespaceId,
            listOf(UserMembershipRole(userId, "MEMBER")),
            callerIsSuperAdmin = true,
        )

        verify(exactly = 1) {
            permissionService.applyShareBatch(
                EntityType.NAMESPACE,
                namespaceId.toString(),
                listOf(userId.toString() to PermissionRelation.MEMBER),
            )
        }
    }

    "updateMembers allows a namespace-write (non-super-admin) caller to change an existing member's role" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns mapOf(userId.toString() to PermissionRelation.MEMBER)
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns emptyList()
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.MEMBER)
        } returns emptyList()
        every { userService.findByIds(any()) } returns listOf(user)
        every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(userId.toString())

        service.updateMembers(
            namespaceId,
            listOf(UserMembershipRole(userId, "ADMIN")),
            callerIsSuperAdmin = false,
        )

        verify(exactly = 1) {
            permissionService.applyShareBatch(
                EntityType.NAMESPACE,
                namespaceId.toString(),
                listOf(userId.toString() to PermissionRelation.ADMIN),
            )
        }
    }

    "updateMembers skips the share batch when no role actually changes" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns mapOf(userId.toString() to PermissionRelation.ADMIN)
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns listOf(userId.toString())
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.MEMBER)
        } returns emptyList()
        every { userService.findByIds(any()) } returns listOf(user)

        service.updateMembers(
            namespaceId,
            listOf(UserMembershipRole(userId, "ADMIN")),
            callerIsSuperAdmin = false,
        )

        verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
    }

    "updateMembers revokes an existing member without requiring super-admin" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns mapOf(userId.toString() to PermissionRelation.MEMBER)
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns emptyList()
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.MEMBER)
        } returns emptyList()
        every { userService.findByIds(any()) } returns emptyList()
        every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(userId.toString())

        service.updateMembers(
            namespaceId,
            listOf(UserMembershipRole(userId, null)),
            callerIsSuperAdmin = false,
        )

        verify(exactly = 1) {
            permissionService.applyShareBatch(
                EntityType.NAMESPACE,
                namespaceId.toString(),
                listOf(userId.toString() to null),
            )
        }
    }

    "updateMembers throws 422 when the update would leave the namespace with no ADMIN" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns mapOf(userId.toString() to PermissionRelation.ADMIN)
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns listOf(userId.toString())

        shouldThrow<UnprocessableEntityException> {
            service.updateMembers(
                namespaceId,
                listOf(UserMembershipRole(userId, null)),
                callerIsSuperAdmin = true,
            )
        }
        verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
    }

    "updateMembers allows demoting the sole ADMIN when another user is promoted to ADMIN in the same call" {
        val otherUserId = UUID.randomUUID()
        val otherUser = User(
            metadata = EntityMetadata(id = otherUserId),
            externalId = "other@example.com",
            email = "other@example.com",
            isAdmin = false,
        )
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(
                EntityType.NAMESPACE,
                namespaceId.toString(),
                match { it.containsAll(listOf(userId.toString(), otherUserId.toString())) },
            )
        } returns mapOf(
            userId.toString() to PermissionRelation.ADMIN,
            otherUserId.toString() to PermissionRelation.MEMBER,
        )
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns listOf(userId.toString())
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.MEMBER)
        } returns emptyList()
        every { userService.findByIds(any()) } returns listOf(user)
        every { permissionService.applyShareBatch(any(), any(), any()) } returns emptyList()

        service.updateMembers(
            namespaceId,
            listOf(UserMembershipRole(userId, "MEMBER"), UserMembershipRole(otherUserId, "ADMIN")),
            callerIsSuperAdmin = true,
        )

        verify(exactly = 1) {
            permissionService.applyShareBatch(
                EntityType.NAMESPACE,
                namespaceId.toString(),
                listOf(
                    userId.toString() to PermissionRelation.MEMBER,
                    otherUserId.toString() to PermissionRelation.ADMIN,
                ),
            )
        }
    }
    // -------------------------------------------------------------------------
    // updateMembers: MAINTAINER
    // -------------------------------------------------------------------------

    "updateMembers sends a Member -> MAINTAINER change to the share batch" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns mapOf(userId.toString() to PermissionRelation.MEMBER)
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns emptyList()
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.MEMBER)
        } returns emptyList()
        every { userService.findByIds(any()) } returns listOf(user)
        every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(userId.toString())

        service.updateMembers(namespaceId, listOf(UserMembershipRole(userId, "MAINTAINER")), callerIsSuperAdmin = false)

        verify(exactly = 1) {
            permissionService.applyShareBatch(
                EntityType.NAMESPACE,
                namespaceId.toString(),
                listOf(userId.toString() to PermissionRelation.MAINTAINER),
            )
        }
    }

    "updateMembers rejects an unknown role with 422 before any write, whether or not Bean Validation ran" {
        every { namespaceService.getById(namespaceId) } returns namespace

        shouldThrow<UnprocessableEntityException> {
            service.updateMembers(namespaceId, listOf(UserMembershipRole(userId, "OWNER")), callerIsSuperAdmin = true)
        }
        verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
    }

    "updateMembers refuses to demote the last ADMIN to MAINTAINER: a Maintainer is not an admin" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns mapOf(userId.toString() to PermissionRelation.ADMIN)
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns listOf(userId.toString())

        shouldThrow<UnprocessableEntityException> {
            service.updateMembers(namespaceId, listOf(UserMembershipRole(userId, "MAINTAINER")), callerIsSuperAdmin = true)
        }
        verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
    }

    "updateMembers does not count an existing Maintainer as the remaining admin" {
        every { namespaceService.getById(namespaceId) } returns namespace
        every {
            permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString()))
        } returns mapOf(userId.toString() to PermissionRelation.ADMIN)
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, namespaceId.toString(), PermissionRelation.ADMIN)
        } returns listOf(userId.toString())

        shouldThrow<UnprocessableEntityException> {
            service.updateMembers(namespaceId, listOf(UserMembershipRole(userId, "MEMBER")), callerIsSuperAdmin = true)
        }
    }

})
