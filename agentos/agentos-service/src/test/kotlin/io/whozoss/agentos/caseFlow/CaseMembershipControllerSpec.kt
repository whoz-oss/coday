package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.membership.CaseGuestCandidate
import io.whozoss.agentos.sdk.api.membership.CaseGuestInviteRequest
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.api.user.UserMembershipRole
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * Unit tests for [CaseMembershipController].
 *
 * Covers: existence gate, delegation to [PermissionService.applyShareBatch],
 * self-modification filtering, the namespace-membership rule for every invitation (super-admins
 * included), and the return of the resulting member list.
 */
class CaseMembershipControllerSpec :
    StringSpec({

        val caseService = mockk<CaseService>()
        val userService = mockk<UserService>()
        val permissionService = mockk<PermissionService>()
        val caseAddedNotifier = mockk<CaseAddedNotifier>(relaxed = true)
        val controller = CaseMembershipController(caseService, userService, permissionService, caseAddedNotifier)

        val caseId = UUID.randomUUID()
        val callerId = UUID.randomUUID()
        val targetUserId = UUID.randomUUID()
        val namespaceId = UUID.randomUUID()

        val caller =
            User(
                metadata = EntityMetadata(id = callerId),
                externalId = "caller@example.com",
                email = "caller@example.com",
                isAdmin = false,
            )
        val caseEntity =
            Case(
                metadata = EntityMetadata(id = caseId),
                namespaceId = namespaceId,
                status = CaseStatus.CREATED,
                title = "test case",
            )

        fun stubCurrentMembers(
            adminIds: List<String> = emptyList(),
            memberIds: List<String> = emptyList(),
        ) {
            every {
                permissionService.listUsersWithPermission(EntityType.CASE, caseId.toString(), PermissionRelation.ADMIN)
            } returns adminIds
            every {
                permissionService.listUsersWithPermission(EntityType.CASE, caseId.toString(), PermissionRelation.MEMBER)
            } returns memberIds
        }

        /** Stubs the direct relations found on the case and on its namespace for any looked-up user ids. */
        fun stubRelations(
            onCase: Map<String, PermissionRelation> = emptyMap(),
            onNamespace: Map<String, PermissionRelation> = emptyMap(),
        ) {
            every {
                permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any())
            } answers { onCase.filterKeys { it in thirdArg<Collection<String>>() } }
            every {
                permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any())
            } answers { onNamespace.filterKeys { it in thirdArg<Collection<String>>() } }
        }

        val targetUser =
            User(
                metadata = EntityMetadata(id = targetUserId),
                externalId = "target@example.com",
                email = "target@example.com",
                isAdmin = false,
            )

        beforeTest { clearAllMocks() }

        // -------------------------------------------------------------------------
        // GET /{entityId}/members
        // -------------------------------------------------------------------------

        "getMembers returns the current member list" {
            every { caseService.getById(caseId) } returns caseEntity
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            stubRelations(onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            val targetUser =
                User(
                    metadata = EntityMetadata(id = targetUserId),
                    externalId = "target@example.com",
                    email = "target@example.com",
                    isAdmin = false,
                )
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            val result = controller.getMembers(caseId)

            result.size shouldBe 1
            result[0].id shouldBe targetUserId
            result[0].role shouldBe "MEMBER"
            result[0].guest shouldBe false
        }

        "getMembers flags a member without a namespace relation as guest, and a super-admin never" {
            val superAdminId = UUID.randomUUID()
            val superAdmin = targetUser.copy(metadata = EntityMetadata(id = superAdminId), externalId = "root@example.com", isAdmin = true)
            val namespaceMemberId = UUID.randomUUID()
            val namespaceMember = targetUser.copy(metadata = EntityMetadata(id = namespaceMemberId), externalId = "ns@example.com")
            every { caseService.getById(caseId) } returns caseEntity
            stubCurrentMembers(
                memberIds = listOf(targetUserId.toString(), superAdminId.toString(), namespaceMemberId.toString()),
            )
            stubRelations(onNamespace = mapOf(namespaceMemberId.toString() to PermissionRelation.MEMBER))
            every { userService.findByIds(any()) } returns listOf(targetUser, superAdmin, namespaceMember)

            val result = controller.getMembers(caseId).associate { it.id to it.guest }

            result shouldBe mapOf(targetUserId to true, superAdminId to false, namespaceMemberId to false)
        }

        "getMembers returns 404 when case not found" {
            every { caseService.getById(caseId) } throws ResourceNotFoundException("Case not found: $caseId")

            shouldThrow<ResourceNotFoundException> { controller.getMembers(caseId) }
        }

        "getMembers returns empty list when case has no members" {
            every { caseService.getById(caseId) } returns caseEntity
            stubCurrentMembers()

            controller.getMembers(caseId) shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // PATCH /{entityId}/members
        // -------------------------------------------------------------------------

        "updateMembers applies the batch and returns resulting member list" {
            val members = listOf(UserMembershipRole(targetUserId, "MEMBER"))
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            every {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.MEMBER),
                )
            } returns listOf(targetUserId.toString())
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            val result = controller.updateMembers(caseId, members)

            result.size shouldBe 1
            result[0].id shouldBe targetUserId
            verify(exactly = 1) {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.MEMBER),
                )
            }
        }

        "updateMembers silently filters self-modification entries" {
            val members =
                listOf(
                    UserMembershipRole(callerId, "ADMIN"), // self — filtered
                    UserMembershipRole(targetUserId, "MEMBER"),
                )
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            every {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.MEMBER),
                )
            } returns listOf(targetUserId.toString())
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            controller.updateMembers(caseId, members)

            // Only the non-self entry reaches applyShareBatch
            verify(exactly = 1) {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.MEMBER),
                )
            }
        }

        "updateMembers skips applyShareBatch when all entries are self-modification" {
            val members = listOf(UserMembershipRole(callerId, "ADMIN"))
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubCurrentMembers()

            controller.updateMembers(caseId, members)

            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
        }

        "updateMembers returns 404 when case not found" {
            every { caseService.getById(caseId) } throws ResourceNotFoundException("Case not found: $caseId")
            every { userService.getCurrentUser() } returns caller

            shouldThrow<ResourceNotFoundException> {
                controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "MEMBER")))
            }
        }

        "updateMembers revokes a user when role is null" {
            val members = listOf(UserMembershipRole(targetUserId, null))
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            every {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to null),
                )
            } returns emptyList()
            stubCurrentMembers()

            controller.updateMembers(caseId, members)

            verify(exactly = 1) {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to null),
                )
            }
            // Revocations never trigger the namespace lookups
            verify(exactly = 0) { permissionService.listRelationsForUsers(any(), any(), any()) }
        }

        "updateMembers lets a non-super-admin invite a member of the case's namespace" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onNamespace = mapOf(targetUserId.toString() to PermissionRelation.ADMIN))
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "ADMIN")))

            verify(exactly = 1) {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.ADMIN),
                )
            }
        }

        "updateMembers rejects a non-super-admin inviting a user outside the case's namespace" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations() // no relation on the case nor on the namespace

            val ex =
                shouldThrow<UnprocessableEntityException> {
                    controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "MEMBER")))
                }

            ex.message shouldContain targetUserId.toString()
            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
        }

        "updateMembers does not require namespace membership to change the role of an existing case member to MEMBER" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onCase = mapOf(targetUserId.toString() to PermissionRelation.ADMIN))
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers() // nobody left to resolve, so the result needs no namespace lookup

            controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "MEMBER")))

            verify(exactly = 1) {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.MEMBER),
                )
            }
            verify(exactly = 0) {
                permissionService.listRelationsForUsers(EntityType.NAMESPACE, any(), any())
            }
        }

        "updateMembers rejects promoting a guest of the case (no namespace relation) to ADMIN" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onCase = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            val ex =
                shouldThrow<UnprocessableEntityException> {
                    controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "ADMIN")))
                }

            ex.message shouldContain targetUserId.toString()
            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
        }

        "updateMembers lets a super-admin without a namespace relation be promoted to ADMIN" {
            val superAdminTarget = targetUser.copy(isAdmin = true)
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onCase = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(superAdminTarget)
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers(adminIds = listOf(targetUserId.toString()))

            controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "ADMIN")))

            verify(exactly = 1) {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.ADMIN),
                )
            }
        }

        "updateMembers rejects a super-admin inviting a user outside the case's namespace" {
            val superAdmin = caller.copy(isAdmin = true)
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns superAdmin
            stubRelations() // no relation on the case nor on the namespace

            val ex =
                shouldThrow<UnprocessableEntityException> {
                    controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "MEMBER")))
                }

            ex.message shouldContain targetUserId.toString()
            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // POST /{entityId}/guests
        // -------------------------------------------------------------------------

        fun invite(
            externalId: String = targetUser.externalId,
            acknowledged: Boolean = true,
        ) = controller.inviteGuest(caseId, CaseGuestInviteRequest(externalId, acknowledged))

        "inviteGuest refuses an invitation without the risk acknowledgement, with a 400 and no write" {
            shouldThrow<BadRequestException> { invite(acknowledged = false) }

            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
        }

        "inviteGuest refuses a blank externalId with a 400 and no write" {
            shouldThrow<BadRequestException> { invite(externalId = "   ") }

            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
        }

        "inviteGuest returns 404 when the case is not found" {
            every { caseService.getById(caseId) } throws ResourceNotFoundException("Case not found: $caseId")

            shouldThrow<ResourceNotFoundException> { invite() }
        }

        "inviteGuest refuses an unknown user with a 422, without creating it" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.findByExternalId("ghost@example.com") } returns null

            shouldThrow<UnprocessableEntityException> { invite(externalId = "ghost@example.com") }

            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
            verify(exactly = 0) { userService.resolveOrCreateByExternalId(any()) }
        }

        "inviteGuest refuses the caller with a 422" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.findByExternalId(caller.externalId) } returns caller
            every { userService.getCurrentUser() } returns caller

            shouldThrow<UnprocessableEntityException> { invite(externalId = caller.externalId) }

            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
        }

        "inviteGuest gives the MEMBER role to a user outside the namespace, and flags them as guest" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.findByExternalId(targetUser.externalId) } returns targetUser
            every { userService.getCurrentUser() } returns caller
            stubRelations() // no relation on the case nor on the namespace
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            val result = invite(externalId = "  ${targetUser.externalId}  ")

            verify(exactly = 1) {
                permissionService.applyShareBatch(
                    EntityType.CASE,
                    caseId.toString(),
                    listOf(targetUserId.toString() to PermissionRelation.MEMBER),
                )
            }
            result.map { it.id to it.guest } shouldBe listOf(targetUserId to true)
        }

        "inviteGuest does not write nor downgrade a user already on the case" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.findByExternalId(targetUser.externalId) } returns targetUser
            every { userService.getCurrentUser() } returns caller
            stubRelations(
                onCase = mapOf(targetUserId.toString() to PermissionRelation.ADMIN),
                onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER),
            )
            stubCurrentMembers(adminIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            val result = invite()

            verify(exactly = 0) { permissionService.applyShareBatch(any(), any(), any()) }
            result.map { it.role } shouldBe listOf("ADMIN")
        }

        // -------------------------------------------------------------------------
        // Notifications of the users newly added
        // -------------------------------------------------------------------------

        "updateMembers notifies exactly the user newly added, with the role granted" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "MEMBER")))

            verify(exactly = 1) {
                caseAddedNotifier.notifyAdded(caseEntity, caller, mapOf(targetUserId to PermissionRelation.MEMBER), any())
            }
        }

        "updateMembers does not notify a role change of a user already on the case" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(
                onCase = mapOf(targetUserId.toString() to PermissionRelation.MEMBER),
                onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER),
            )
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers(adminIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "ADMIN")))

            verify(exactly = 0) { caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        "updateMembers does not notify a revocation" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers()

            controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, null)))

            verify(exactly = 0) { caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        "updateMembers never notifies the caller, whose own entry is filtered out" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubCurrentMembers()

            controller.updateMembers(caseId, listOf(UserMembershipRole(callerId, "ADMIN")))

            verify(exactly = 0) { caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        "updateMembers does not notify a user the share did not apply to" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            every { permissionService.applyShareBatch(any(), any(), any()) } returns emptyList()
            stubCurrentMembers()

            controller.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "MEMBER")))

            verify(exactly = 0) { caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        "updateMembers still succeeds and returns the members when the notification fails" {
            val failing =
                CaseMembershipController(
                    caseService,
                    userService,
                    permissionService,
                    CaseAddedNotifier({ error("inbox down") }, com.fasterxml.jackson.databind.ObjectMapper()),
                )
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            stubRelations(onNamespace = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            val result = failing.updateMembers(caseId, listOf(UserMembershipRole(targetUserId, "MEMBER")))

            result.map { it.id } shouldBe listOf(targetUserId)
        }

        "inviteGuest notifies the guest once, as MEMBER" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.findByExternalId(targetUser.externalId) } returns targetUser
            every { userService.getCurrentUser() } returns caller
            stubRelations()
            every { permissionService.applyShareBatch(any(), any(), any()) } returns listOf(targetUserId.toString())
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            invite()

            verify(exactly = 1) {
                caseAddedNotifier.notifyAdded(caseEntity, caller, mapOf(targetUserId to PermissionRelation.MEMBER), any())
            }
        }

        "inviteGuest does not notify a user already on the case" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.findByExternalId(targetUser.externalId) } returns targetUser
            every { userService.getCurrentUser() } returns caller
            stubRelations(onCase = mapOf(targetUserId.toString() to PermissionRelation.MEMBER))
            stubCurrentMembers(memberIds = listOf(targetUserId.toString()))
            every { userService.findByIds(listOf(targetUserId)) } returns listOf(targetUser)

            invite()

            verify(exactly = 0) { caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // GET /{entityId}/guest-candidates
        // -------------------------------------------------------------------------

        fun candidateUser(
            externalId: String,
            isAdmin: Boolean = false,
        ) = User(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            externalId = externalId,
            email = externalId,
            firstname = "First",
            lastname = "Last",
            isAdmin = isAdmin,
            bio = "private bio",
        )

        "searchGuestCandidates returns nothing, without any lookup, for a query under two characters" {
            listOf("", " ", "a", "  a  ").forEach { query ->
                controller.searchGuestCandidates(caseId, query) shouldBe emptyList()
            }

            verify(exactly = 0) { userService.search(any(), any()) }
            verify(exactly = 0) { permissionService.listRelationsForUsers(any(), any(), any()) }
        }

        "searchGuestCandidates returns 404 when the case is not found" {
            every { caseService.getById(caseId) } throws ResourceNotFoundException("Case not found: $caseId")

            shouldThrow<ResourceNotFoundException> { controller.searchGuestCandidates(caseId, "ja") }
        }

        "searchGuestCandidates leaves out the caller, the users on the case, the namespace members and the super-admins" {
            val outsider = candidateUser("outsider@example.com")
            val onCase = candidateUser("oncase@example.com")
            val namespaceMember = candidateUser("ns@example.com")
            val superAdmin = candidateUser("root@example.com", isAdmin = true)
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            every { userService.search("example", any()) } returns
                listOf(caller, onCase, namespaceMember, superAdmin, outsider)
            stubRelations(
                onCase = mapOf(onCase.id.toString() to PermissionRelation.MEMBER),
                onNamespace = mapOf(namespaceMember.id.toString() to PermissionRelation.MEMBER),
            )

            val result = controller.searchGuestCandidates(caseId, "  example ")

            result.map { it.externalId } shouldBe listOf("outsider@example.com")
            verify(exactly = 1) { userService.search("example", CaseMembershipController.GUEST_SEARCH_FETCH_LIMIT) }
        }

        "searchGuestCandidates caps the result at 20 and keeps the search order" {
            val outsiders = (1..30).map { candidateUser("user%02d@example.com".format(it)) }
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            every { userService.search("user", any()) } returns outsiders
            stubRelations()

            val result = controller.searchGuestCandidates(caseId, "user")

            result.map { it.externalId } shouldBe outsiders.take(CaseMembershipController.MAX_GUEST_CANDIDATES).map { it.externalId }
            result.size shouldBe 20
        }

        "searchGuestCandidates exposes only the id, external id, email and names" {
            val outsider = candidateUser("outsider@example.com")
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            every { userService.search("out", any()) } returns listOf(outsider)
            stubRelations()

            val result = controller.searchGuestCandidates(caseId, "out")

            result shouldBe
                listOf(
                    CaseGuestCandidate(
                        id = outsider.id,
                        externalId = "outsider@example.com",
                        email = "outsider@example.com",
                        firstname = "First",
                        lastname = "Last",
                    ),
                )
        }

        "searchGuestCandidates looks no relation up when the search finds nobody" {
            every { caseService.getById(caseId) } returns caseEntity
            every { userService.getCurrentUser() } returns caller
            every { userService.search("zz", any()) } returns emptyList()

            controller.searchGuestCandidates(caseId, "zz") shouldBe emptyList()

            verify(exactly = 0) { permissionService.listRelationsForUsers(any(), any(), any()) }
        }
    })
