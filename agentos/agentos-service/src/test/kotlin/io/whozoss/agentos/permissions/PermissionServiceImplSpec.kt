package io.whozoss.agentos.permissions

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

class PermissionServiceImplSpec :
    StringSpec({

        val mockUserService = mockk<UserService>()
        val mockPermissionRepository = mockk<PermissionRepository>()
        val mockPermissionCache = mockk<PermissionCache>()

        val permissionService =
            PermissionServiceImpl(
                userService = mockUserService,
                permissionRepository = mockPermissionRepository,
                permissionCache = mockPermissionCache,
            )

        val userId = UUID.randomUUID().toString()
        val entityId = UUID.randomUUID().toString()
        val entityType = EntityType.CASE

        beforeTest {
            clearAllMocks()
        }

        "should return true for super-admin users bypassing all checks" {
            // Given
            val adminUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "admin@example.com",
                    email = "admin@example.com",
                    isAdmin = true,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns adminUser

            // When
            val result = permissionService.hasPermission(userId, entityType, entityId, Action.DELETE)

            // Then
            result shouldBe true
            verify(exactly = 0) { mockPermissionCache.get(any<String>()) }
            verify(exactly = 0) { mockPermissionRepository.hasDirectPermission(any(), any(), any(), any()) }
        }

        "should return cached result when available" {
            // Given
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            every {
                mockPermissionCache.get(
                    "perm:$userId:$entityType:$entityId:${Action.READ}",
                )
            } returns true

            // When
            val result = permissionService.hasPermission(userId, entityType, entityId, Action.READ)

            // Then
            result shouldBe true
            verify(exactly = 0) { mockPermissionRepository.hasDirectPermission(any(), any(), any(), any()) }
        }

        "should check direct permissions when not cached" {
            // Given
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            every { mockPermissionCache.get(any<String>()) } returns null
            every { mockPermissionCache.put(any(), any()) } just Runs
            every {
                mockPermissionRepository.hasDirectPermission(userId, entityType, entityId, PermissionRelation.MEMBER)
            } returns true
            every {
                mockPermissionRepository.hasTransitivePermission(any(), any(), any(), any())
            } returns false

            // When
            val result = permissionService.hasPermission(userId, entityType, entityId, Action.READ)

            // Then
            result shouldBe true
            verify { mockPermissionCache.put(any(), true) }
        }

        "should check transitive permissions when direct permission denied" {
            // Given
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            every { mockPermissionCache.get(any<String>()) } returns null
            every { mockPermissionCache.put(any(), any()) } just Runs
            every {
                mockPermissionRepository.hasDirectPermission(any(), any(), any(), any())
            } returns false
            every {
                mockPermissionRepository.hasTransitivePermission(userId, entityType, entityId, PermissionRelation.ADMIN)
            } returns true

            // When
            val result = permissionService.hasPermission(userId, entityType, entityId, Action.WRITE)

            // Then
            result shouldBe true
            verify { mockPermissionCache.put(any(), true) }
        }

        "should return false when user not found — falls through to direct/transitive checks which deny" {
            // User not found means isAdmin is null/false — no bypass. The code then
            // proceeds to the normal evaluation path, which returns false here because
            // neither direct nor transitive permission is granted.
            every { mockUserService.findById(UUID.fromString(userId)) } returns null
            every { mockPermissionCache.get(any<String>()) } returns null
            every { mockPermissionCache.put(any(), any()) } just Runs
            every {
                mockPermissionRepository.hasDirectPermission(any(), any(), any(), any())
            } returns false
            every {
                mockPermissionRepository.hasTransitivePermission(any(), any(), any(), any())
            } returns false

            val result = permissionService.hasPermission(userId, entityType, entityId, Action.READ)

            result shouldBe false
        }

        "should return false (fail-closed) on invalid UUID" {
            // Given
            val invalidUserId = "not-a-uuid"

            // When
            val result = permissionService.hasPermission(invalidUserId, entityType, entityId, Action.READ)

            // Then
            result shouldBe false
        }

        "should return false (fail-closed) on any exception" {
            // Given
            every { mockUserService.findById(any()) } throws RuntimeException("Database error")

            // When
            val result = permissionService.hasPermission(userId, entityType, entityId, Action.READ)

            // Then
            result shouldBe false
        }

        "should invalidate entire cache when granting permission" {
            // Given
            every {
                mockPermissionRepository.grantPermission(userId, entityType, entityId, PermissionRelation.ADMIN)
            } just Runs
            every { mockPermissionCache.clear() } just Runs

            // When
            permissionService.grantPermission(userId, entityType, entityId, PermissionRelation.ADMIN)

            // Then
            verify { mockPermissionCache.clear() }
            verify { mockPermissionRepository.grantPermission(userId, entityType, entityId, PermissionRelation.ADMIN) }
        }

        "should invalidate entire cache when revoking permission" {
            // Given
            every {
                mockPermissionRepository.revokePermission(userId, entityType, entityId, PermissionRelation.MEMBER)
            } just Runs
            every { mockPermissionCache.clear() } just Runs

            // When
            permissionService.revokePermission(userId, entityType, entityId, PermissionRelation.MEMBER)

            // Then
            verify { mockPermissionCache.clear() }
            verify { mockPermissionRepository.revokePermission(userId, entityType, entityId, PermissionRelation.MEMBER) }
        }

        "applyShareBatch should delegate to the repository and invalidate entire cache" {
            // Given
            val entries =
                listOf<Pair<String, PermissionRelation?>>(
                    userId to PermissionRelation.ADMIN,
                    UUID.randomUUID().toString() to null,
                )
            every { mockPermissionRepository.applyShareBatch(entityType, entityId, entries) } returns listOf(userId)
            every { mockPermissionCache.clear() } just Runs

            // When
            val result = permissionService.applyShareBatch(entityType, entityId, entries)

            // Then
            result shouldBe listOf(userId)
            verify { mockPermissionRepository.applyShareBatch(entityType, entityId, entries) }
            verify { mockPermissionCache.clear() }
        }

        "applyShareBatch should skip the repository and cache entirely for an empty batch" {
            // When
            val result = permissionService.applyShareBatch(entityType, entityId, emptyList())

            // Then
            result shouldBe emptyList()
            verify(exactly = 0) { mockPermissionRepository.applyShareBatch(any(), any(), any()) }
            verify(exactly = 0) { mockPermissionCache.clear() }
        }

        "READ action should accept MEMBER or ADMIN permission" {
            // Given
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            every { mockPermissionCache.get(any<String>()) } returns null
            every { mockPermissionCache.put(any(), any()) } just Runs
            every {
                mockPermissionRepository.hasDirectPermission(userId, entityType, entityId, PermissionRelation.MEMBER)
            } returns true

            // When
            val result = permissionService.hasPermission(userId, entityType, entityId, Action.READ)

            // Then
            result shouldBe true
        }

        "WRITE action should require ADMIN permission" {
            // Given
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            every { mockPermissionCache.get(any<String>()) } returns null
            every { mockPermissionCache.put(any(), any()) } just Runs
            every {
                mockPermissionRepository.hasDirectPermission(userId, entityType, entityId, PermissionRelation.ADMIN)
            } returns false
            every {
                mockPermissionRepository.hasTransitivePermission(any(), any(), any(), any())
            } returns false

            // When
            val result = permissionService.hasPermission(userId, entityType, entityId, Action.WRITE)

            // Then
            result shouldBe false
        }

        "should return empty list when listing entities fails" {
            // listEntitiesForUser does not resolve the user — no userService stub needed.
            every {
                mockPermissionRepository.listEntitiesForUser(any(), any(), any())
            } throws RuntimeException("Database error")

            val result = permissionService.listEntitiesForUser(userId, entityType, Action.READ)

            result shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // Platform-scope (entityId = null)
        // -------------------------------------------------------------------------

        "platform-scope READ is granted to any non-admin authenticated user" {
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser

            val result = permissionService.hasPermission(userId, EntityType.AGENT_CONFIG, null, Action.READ)

            result shouldBe true
            // Repository must NOT be consulted — no entityId to query.
            verify(exactly = 0) { mockPermissionRepository.hasDirectPermission(any(), any(), any(), any()) }
            verify(exactly = 0) { mockPermissionCache.get(any<String>()) }
        }

        "platform-scope WRITE is denied for non-admin users" {
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser

            val result = permissionService.hasPermission(userId, EntityType.AGENT_CONFIG, null, Action.WRITE)

            result shouldBe false
            verify(exactly = 0) { mockPermissionRepository.hasDirectPermission(any(), any(), any(), any()) }
        }

        "platform-scope DELETE is denied for non-admin users" {
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser

            val result = permissionService.hasPermission(userId, EntityType.AGENT_CONFIG, null, Action.DELETE)

            result shouldBe false
            verify(exactly = 0) { mockPermissionRepository.hasDirectPermission(any(), any(), any(), any()) }
        }

        "platform-scope WRITE is granted to super-admin via the existing bypass" {
            val adminUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "admin@example.com",
                    email = "admin@example.com",
                    isAdmin = true,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns adminUser

            val result = permissionService.hasPermission(userId, EntityType.AGENT_CONFIG, null, Action.WRITE)

            result shouldBe true
            verify(exactly = 0) { mockPermissionRepository.hasDirectPermission(any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // filterVisibleIds — batch authorization (story 5-3)
        // -------------------------------------------------------------------------

        "filterVisibleIds returns the subset reported visible by the repository" {
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            val id1 = UUID.randomUUID().toString()
            val id2 = UUID.randomUUID().toString()
            val id3 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1, id2, id3), PermissionRelation.MEMBER)
            } returns setOf(id1, id3)

            permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1, id2, id3), Action.READ) shouldBe setOf(id1, id3)
        }

        "filterVisibleIds maps WRITE/DELETE actions to ADMIN relation" {
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            val id1 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1), PermissionRelation.ADMIN)
            } returns setOf(id1)

            permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1), Action.WRITE) shouldBe setOf(id1)
            permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1), Action.DELETE) shouldBe setOf(id1)

            verify(exactly = 2) {
                mockPermissionRepository.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1), PermissionRelation.ADMIN)
            }
        }

        "filterVisibleIds short-circuits to empty set on empty input WITHOUT touching the repository" {
            val result = permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, emptyList(), Action.READ)

            result shouldBe emptySet()
            verify(exactly = 0) { mockPermissionRepository.filterVisibleIds(any(), any(), any(), any()) }
        }

        "filterVisibleIds returns empty set when no candidate id is visible" {
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            val id1 = UUID.randomUUID().toString()
            val id2 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1, id2), PermissionRelation.MEMBER)
            } returns emptySet()

            permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1, id2), Action.READ) shouldBe emptySet()
        }

        "filterVisibleIds returns empty set (fail-closed) when the repository throws" {
            val regularUser =
                User(
                    metadata = EntityMetadata(id = UUID.fromString(userId)),
                    externalId = "user@example.com",
                    email = "user@example.com",
                    isAdmin = false,
                )
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser
            val id1 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.filterVisibleIds(any(), any(), any(), any())
            } throws RuntimeException("Cypher failure")

            permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1), Action.READ) shouldBe emptySet()
        }

        // -------------------------------------------------------------------------
        // listRelationsForUsers
        // -------------------------------------------------------------------------

        "listRelationsForUsers returns a map of userId to PermissionRelation" {
            val id1 = UUID.randomUUID().toString()
            val id2 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.listRelationsForUsers(entityType, entityId, listOf(id1, id2))
            } returns mapOf(id1 to PermissionRelation.ADMIN, id2 to PermissionRelation.MEMBER)

            val result = permissionService.listRelationsForUsers(entityType, entityId, listOf(id1, id2))

            result shouldBe mapOf(id1 to PermissionRelation.ADMIN, id2 to PermissionRelation.MEMBER)
        }

        "listRelationsForUsers returns empty map when no users have a relation" {
            val id1 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.listRelationsForUsers(entityType, entityId, listOf(id1))
            } returns emptyMap()

            permissionService.listRelationsForUsers(entityType, entityId, listOf(id1)) shouldBe emptyMap()
        }

        "listRelationsForUsers rethrows when the repository throws instead of reporting no relation" {
            val id1 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.listRelationsForUsers(any(), any(), any())
            } throws RuntimeException("Cypher failure")

            shouldThrow<RuntimeException> {
                permissionService.listRelationsForUsers(entityType, entityId, listOf(id1))
            }.message shouldBe "Cypher failure"
        }

        "filterVisibleIds delegates to the repository for super-admin (no service-level bypass)" {
            // Super-admin access to platform entities is handled inside the Cypher query
            // (u.isAdmin = true AND checkPlatform AND e.namespaceId IS NULL), not by a
            // service-level short-circuit. Removed entities are filtered by the query for
            // everyone, including super-admins.
            val id1 = UUID.randomUUID().toString()
            val id2 = UUID.randomUUID().toString()
            every {
                mockPermissionRepository.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1, id2), PermissionRelation.MEMBER)
            } returns setOf(id1, id2)

            val result = permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1, id2), Action.READ)

            result shouldBe setOf(id1, id2)
            verify(exactly = 1) { mockPermissionRepository.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf(id1, id2), PermissionRelation.MEMBER) }
        }

        // ---------------------------------------------------------------------
        // MAINTAINER / MAINTAIN
        // ---------------------------------------------------------------------

        val namespaceId = UUID.randomUUID().toString()

        fun regularUser() =
            User(
                metadata = EntityMetadata(id = UUID.fromString(userId)),
                externalId = "user@example.com",
                email = "user@example.com",
                isAdmin = false,
            )

        "every action maps to its one minimum relation" {
            Action.READ.minimumRelation shouldBe PermissionRelation.MEMBER
            Action.MAINTAIN.minimumRelation shouldBe PermissionRelation.MAINTAINER
            Action.WRITE.minimumRelation shouldBe PermissionRelation.ADMIN
            Action.DELETE.minimumRelation shouldBe PermissionRelation.ADMIN
        }

        "MAINTAIN on platform scope is denied to a non-super-admin and granted to a super-admin" {
            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser()

            permissionService.hasPermission(userId, EntityType.AGENT_CONFIG, null, Action.MAINTAIN) shouldBe false

            every { mockUserService.findById(UUID.fromString(userId)) } returns regularUser().copy(isAdmin = true)
            permissionService.hasPermission(userId, EntityType.AGENT_CONFIG, null, Action.MAINTAIN) shouldBe true
        }

        "listEntitiesForUser and filterVisibleIds use the same MAINTAIN mapping" {
            every { mockPermissionRepository.listEntitiesForUser(userId, EntityType.NAMESPACE, PermissionRelation.MAINTAINER) } returns listOf(namespaceId)
            every {
                mockPermissionRepository.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf("a"), PermissionRelation.MAINTAINER)
            } returns setOf("a")

            permissionService.listEntitiesForUser(userId, EntityType.NAMESPACE, Action.MAINTAIN) shouldBe listOf(namespaceId)
            permissionService.filterVisibleIds(userId, EntityType.AGENT_CONFIG, listOf("a"), Action.MAINTAIN) shouldBe setOf("a")
        }

        "granting MAINTAINER on a Case or a UserGroup is refused with 422 before any write" {
            listOf(EntityType.CASE, EntityType.USER_GROUP, EntityType.AGENT_CONFIG).forEach { type ->
                shouldThrow<UnprocessableEntityException> {
                    permissionService.grantPermission(userId, type, entityId, PermissionRelation.MAINTAINER)
                }
                shouldThrow<UnprocessableEntityException> {
                    permissionService.applyShareBatch(type, entityId, listOf(userId to PermissionRelation.MAINTAINER))
                }
                // a batch that mixes a legal entry with MAINTAINER writes nothing at all
                shouldThrow<UnprocessableEntityException> {
                    permissionService.applyShareBatch(
                        type,
                        entityId,
                        listOf(UUID.randomUUID().toString() to PermissionRelation.MEMBER, userId to PermissionRelation.MAINTAINER),
                    )
                }
            }
            verify(exactly = 0) { mockPermissionRepository.grantPermission(any(), any(), any(), any()) }
            verify(exactly = 0) { mockPermissionRepository.applyShareBatch(any(), any(), any()) }
        }

        "granting MAINTAINER on a Namespace reaches the repository and clears the cache" {
            every { mockPermissionRepository.grantPermission(userId, EntityType.NAMESPACE, namespaceId, PermissionRelation.MAINTAINER) } just Runs
            every { mockPermissionCache.clear() } just Runs

            permissionService.grantPermission(userId, EntityType.NAMESPACE, namespaceId, PermissionRelation.MAINTAINER)

            verify(exactly = 1) { mockPermissionRepository.grantPermission(userId, EntityType.NAMESPACE, namespaceId, PermissionRelation.MAINTAINER) }
            verify(exactly = 1) { mockPermissionCache.clear() }
        }

        "revoking and batch-revoking never need the MAINTAINER guard: null role passes on a Case" {
            every { mockPermissionRepository.applyShareBatch(EntityType.CASE, entityId, listOf(userId to null)) } returns listOf(userId)
            every { mockPermissionCache.clear() } just Runs

            permissionService.applyShareBatch(EntityType.CASE, entityId, listOf(userId to null)) shouldBe listOf(userId)
        }

        // ---------------------------------------------------------------------------------------------
        // readableIds: the batch READ check, super-admin bypass included
        // ---------------------------------------------------------------------------------------------

        "readableIds of nothing is empty and looks nothing up" {
            permissionService.readableIds(userId, EntityType.CASE, emptyList()) shouldBe emptySet()

            verify(exactly = 0) { mockUserService.findById(any(), any()) }
            verify(exactly = 0) { mockPermissionRepository.filterVisibleIds(any(), any(), any(), any()) }
        }

        "readableIds gives a super-admin every id, without asking the graph" {
            every { mockUserService.findById(UUID.fromString(userId)) } returns
                User(metadata = EntityMetadata(id = UUID.fromString(userId)), externalId = "root", isAdmin = true)

            permissionService.readableIds(userId, EntityType.CASE, listOf("a", "b")) shouldBe setOf("a", "b")

            verify(exactly = 0) { mockPermissionRepository.filterVisibleIds(any(), any(), any(), any()) }
        }

        "readableIds gives anybody else the ids the graph lets them read, in one call" {
            every { mockUserService.findById(UUID.fromString(userId)) } returns
                User(metadata = EntityMetadata(id = UUID.fromString(userId)), externalId = "member")
            every {
                mockPermissionRepository.filterVisibleIds(userId, EntityType.CASE, listOf("a", "b", "c"), PermissionRelation.MEMBER)
            } returns setOf("b")

            permissionService.readableIds(userId, EntityType.CASE, listOf("a", "b", "c")) shouldBe setOf("b")

            verify(exactly = 1) { mockPermissionRepository.filterVisibleIds(any(), any(), any(), any()) }
        }

        "readableIds is empty when the graph fails: fail-closed" {
            every { mockUserService.findById(UUID.fromString(userId)) } returns
                User(metadata = EntityMetadata(id = UUID.fromString(userId)), externalId = "member")
            every { mockPermissionRepository.filterVisibleIds(any(), any(), any(), any()) } throws IllegalStateException("down")

            permissionService.readableIds(userId, EntityType.CASE, listOf("a")) shouldBe emptySet()
        }

        "readableIds does not take an unknown user, or a malformed id of user, for a super-admin" {
            every { mockUserService.findById(UUID.fromString(userId)) } returns null
            every { mockPermissionRepository.filterVisibleIds(any(), any(), any(), any()) } returns emptySet()

            permissionService.readableIds(userId, EntityType.CASE, listOf("a")) shouldBe emptySet()
            permissionService.readableIds("not-a-uuid", EntityType.CASE, listOf("a")) shouldBe emptySet()
        }
    })
