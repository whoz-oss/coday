package io.whozoss.agentos.user

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.userGroup.UserGroupRepository
import java.util.*

class UserOffboardingServiceImplUnitSpec :
    StringSpec({

        fun user(
            id: UUID,
            externalId: String = "user-$id@example.com",
        ) = User(metadata = EntityMetadata(id = id), externalId = externalId)

        "revokeNamespaceAccess removes the user from groups within that namespace only" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val userService = mockk<UserService>(relaxed = true)
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccess(userId, namespaceId)

            verify(exactly = 1) { userGroupRepository.removeUserFromGroupsInNamespace(userId.toString(), namespaceId) }
        }

        "revokeNamespaceAccess revokes every relation of the user on the namespace in one batch call" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val userService = mockk<UserService>(relaxed = true)
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccess(userId, namespaceId)

            verify(exactly = 1) {
                permissionService.applyShareBatch(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString() to null))
            }
            verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
        }

        "revokeNamespaceAccess does not touch any other namespace" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val otherNamespaceId = UUID.randomUUID()
            val userService = mockk<UserService>(relaxed = true)
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccess(userId, namespaceId)

            verify(exactly = 0) { permissionService.applyShareBatch(EntityType.NAMESPACE, otherNamespaceId.toString(), any()) }
            verify(exactly = 0) { userGroupRepository.removeUserFromGroupsInNamespace(any(), otherNamespaceId) }
        }

        "revokeNamespaceAccess clears the user permission cache" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val target = user(userId)
            val userService = mockk<UserService> { every { getById(userId) } returns target }
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccess(userId, namespaceId)

            verify(exactly = 1) { permissionService.clearUserCache(userId.toString()) }
        }

        "revokeNamespaceAccess is resilient to an applyShareBatch failure and still clears the cache" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val target = user(userId)
            val userService = mockk<UserService> { every { getById(userId) } returns target }
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)
            every { permissionService.applyShareBatch(EntityType.NAMESPACE, namespaceId.toString(), any()) } throws RuntimeException("boom")

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccess(userId, namespaceId)

            verify(exactly = 1) { permissionService.clearUserCache(userId.toString()) }
        }

        "revokeNamespaceAccessByExternalId resolves the user by externalId and removes them from groups in that namespace" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val target = user(userId, externalId = "bob@example.com")
            val userService = mockk<UserService> { every { findByExternalId("bob@example.com") } returns target }
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccessByExternalId("bob@example.com", namespaceId)

            verify(exactly = 1) { userGroupRepository.removeUserFromGroupsInNamespace(userId.toString(), namespaceId) }
        }

        "revokeNamespaceAccessByExternalId revokes the user's relations in one batch call and clears the cache" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val target = user(userId, externalId = "bob@example.com")
            val userService = mockk<UserService> { every { findByExternalId("bob@example.com") } returns target }
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccessByExternalId("bob@example.com", namespaceId)

            verify(exactly = 1) {
                permissionService.applyShareBatch(EntityType.NAMESPACE, namespaceId.toString(), listOf(userId.toString() to null))
            }
            verify(exactly = 1) { permissionService.clearUserCache(userId.toString()) }
        }

        "revokeNamespaceAccessByExternalId does not touch any other namespace" {
            val userId = UUID.randomUUID()
            val namespaceId = UUID.randomUUID()
            val otherNamespaceId = UUID.randomUUID()
            val target = user(userId, externalId = "bob@example.com")
            val userService = mockk<UserService> { every { findByExternalId("bob@example.com") } returns target }
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)
            service.revokeNamespaceAccessByExternalId("bob@example.com", namespaceId)

            verify(exactly = 0) { permissionService.applyShareBatch(EntityType.NAMESPACE, otherNamespaceId.toString(), any()) }
            verify(exactly = 0) { userGroupRepository.removeUserFromGroupsInNamespace(any(), otherNamespaceId) }
        }

        "revokeNamespaceAccessByExternalId propagates exception from findByExternalId and revokes nothing" {
            val namespaceId = UUID.randomUUID()
            val userService =
                mockk<UserService> {
                    every { findByExternalId("unknown@example.com") } throws RuntimeException("resolution failed")
                }
            val userGroupRepository = mockk<UserGroupRepository>(relaxed = true)
            val permissionService = mockk<PermissionService>(relaxed = true)

            val service = UserOffboardingServiceImpl(userService, userGroupRepository, permissionService)

            shouldThrow<RuntimeException> { service.revokeNamespaceAccessByExternalId("unknown@example.com", namespaceId) }
            verify(exactly = 0) { userGroupRepository.removeUserFromGroupsInNamespace(any(), any()) }
            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
            verify(exactly = 0) { permissionService.clearUserCache(any()) }
        }
    })
