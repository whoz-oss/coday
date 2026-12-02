package io.whozoss.agentos.casePlugin

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseAddedNotifier
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * Unit tests for [CaseSharingService], driven through [CaseSharingService.share]. Each test runs against a small
 * world (`Fixture`): a calling user who may write the case, a case of the caller's namespace, two other users
 * (`alice`, `bob`) who belong to the namespace and hold nothing on the case, and `outsider`, who belongs to no
 * namespace. A test changes only what it is about.
 */
class CaseSharingServiceUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()

        fun user(externalId: String) = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = externalId, email = externalId)

        val caller = user("caller@example.com")
        val alice = user("alice@example.com")
        val bob = user("bob@example.com")
        val outsider = user("outsider@example.com")

        class Fixture {
            val caseRepository = mockk<CaseRepository>()
            val permissionService = mockk<PermissionService>()
            val userService = mockk<UserService>()
            val caseAddedNotifier = mockk<CaseAddedNotifier>(relaxed = true)
            val service = CaseSharingService(caseRepository, permissionService, userService, caseAddedNotifier)

            /** What `applyShareBatch` received, and what `listUsersWithPermission` answers after it. */
            val applied = mutableListOf<List<Pair<String, PermissionRelation?>>>()
            var admins = listOf<String>()
            var members = listOf<String>()

            init {
                every { permissionService.hasPermission(caller.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
                every { caseRepository.findByIds(listOf(caseId)) } returns listOf(Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId))
                every { userService.findByIds(any<Collection<UUID>>()) } answers {
                    listOf(caller, alice, bob, outsider).filter { it.id in firstArg<Collection<UUID>>() }
                }
                every { userService.findByExternalIds(any()) } answers {
                    listOf(caller, alice, bob, outsider).filter { it.externalId in firstArg<Set<String>>() }
                }
                // Nobody holds a relation on the case; everybody but the outsider holds one on the namespace.
                every { permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any()) } returns emptyMap()
                every { permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any()) } answers {
                    thirdArg<Collection<String>>()
                        .filter { it != outsider.id.toString() }
                        .associateWith { PermissionRelation.MEMBER }
                }
                every { permissionService.applyShareBatch(EntityType.CASE, caseId.toString(), any()) } answers {
                    val entries = thirdArg<List<Pair<String, PermissionRelation?>>>()
                    applied += entries
                    admins = entries.filter { it.second == PermissionRelation.ADMIN }.map { it.first }
                    members = entries.filter { it.second == PermissionRelation.MEMBER }.map { it.first }
                    entries.map { it.first }
                }
                every { permissionService.listUsersWithPermission(EntityType.CASE, caseId.toString(), PermissionRelation.ADMIN) } answers { admins }
                every { permissionService.listUsersWithPermission(EntityType.CASE, caseId.toString(), PermissionRelation.MEMBER) } answers { members }
            }

            fun request(vararg entries: CaseShareEntry) =
                CaseShareRequest(
                    callerUserId = caller.id,
                    callerNamespaceId = namespaceId,
                    caseId = caseId,
                    members = entries.toList(),
                )
        }

        fun byId(
            user: User,
            role: PermissionRelation = PermissionRelation.MEMBER,
        ) = CaseShareEntry(userId = user.id, externalId = null, role = role)

        fun byExternalId(
            user: User,
            role: PermissionRelation = PermissionRelation.MEMBER,
        ) = CaseShareEntry(userId = null, externalId = user.externalId, role = role)

        fun refusalOf(share: () -> Any): CaseShareRefusedException = shouldThrow<CaseShareRefusedException> { share() }

        // -------------------------------------------------------------------------
        // Who may share, and which case
        // -------------------------------------------------------------------------

        "a caller without Case WRITE is refused as NOT_FOUND, before the case is read and before anything is written" {
            val f = Fixture()
            every { f.permissionService.hasPermission(caller.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns false

            refusalOf { f.service.share(f.request(byId(alice))) }.reason shouldBe CaseShareRefusal.NOT_FOUND

            verify(exactly = 0) { f.caseRepository.findByIds(any(), any()) }
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "a case that does not exist is NOT_FOUND" {
            val f = Fixture()
            every { f.caseRepository.findByIds(listOf(caseId)) } returns emptyList()

            refusalOf { f.service.share(f.request(byId(alice))) }.reason shouldBe CaseShareRefusal.NOT_FOUND

            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "a case of another namespace is NOT_FOUND, with the same message as a missing one" {
            val f = Fixture()
            every { f.caseRepository.findByIds(listOf(caseId)) } returns
                listOf(Case(metadata = EntityMetadata(id = caseId), namespaceId = UUID.randomUUID()))
            val otherNamespace = refusalOf { f.service.share(f.request(byId(alice))) }

            every { f.permissionService.hasPermission(any(), any(), any(), any()) } returns false
            val noRight = refusalOf { f.service.share(f.request(byId(alice))) }

            otherNamespace.reason shouldBe CaseShareRefusal.NOT_FOUND
            otherNamespace.message shouldBe noRight.message
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // Users
        // -------------------------------------------------------------------------

        "an unknown externalId is UNKNOWN_USER, names it, and nothing is shared" {
            val f = Fixture()

            val refusal = refusalOf { f.service.share(f.request(byId(alice), CaseShareEntry(null, "ghost@example.com", PermissionRelation.MEMBER))) }

            refusal.reason shouldBe CaseShareRefusal.UNKNOWN_USER
            refusal.message shouldContain "ghost@example.com"
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "an unknown userId is UNKNOWN_USER, names it, and nothing is shared" {
            val f = Fixture()
            val ghost = UUID.randomUUID()

            val refusal = refusalOf { f.service.share(f.request(CaseShareEntry(ghost, null, PermissionRelation.ADMIN))) }

            refusal.reason shouldBe CaseShareRefusal.UNKNOWN_USER
            refusal.message shouldContain ghost.toString()
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "the caller's own entry is dropped, the others are applied" {
            val f = Fixture()

            f.service.share(f.request(byId(caller, PermissionRelation.MEMBER), byId(alice)))

            f.applied.single() shouldBe listOf(alice.id.toString() to PermissionRelation.MEMBER)
        }

        "the caller alone is NOTHING_TO_SHARE, whether given by id or by externalId" {
            val f = Fixture()

            refusalOf { f.service.share(f.request(byId(caller))) }.reason shouldBe CaseShareRefusal.NOTHING_TO_SHARE
            refusalOf { f.service.share(f.request(byExternalId(caller))) }.reason shouldBe CaseShareRefusal.NOTHING_TO_SHARE

            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // Namespace boundary
        // -------------------------------------------------------------------------

        "an invitee outside the namespace is NOT_IN_NAMESPACE, named, and nothing is shared, even for the others" {
            val f = Fixture()

            val refusal = refusalOf { f.service.share(f.request(byId(alice), byId(outsider))) }

            refusal.reason shouldBe CaseShareRefusal.NOT_IN_NAMESPACE
            refusal.message shouldContain outsider.externalId
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "a user already on the case needs no relation on the namespace to be invited again, as a MEMBER" {
            val f = Fixture()
            every { f.permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any()) } returns
                mapOf(outsider.id.toString() to PermissionRelation.MEMBER)

            f.service.share(f.request(byId(outsider, PermissionRelation.MEMBER)))

            f.applied.single() shouldBe listOf(outsider.id.toString() to PermissionRelation.MEMBER)
        }

        // -------------------------------------------------------------------------
        // Guests
        // -------------------------------------------------------------------------

        "ADMIN for a guest already on the case is GUEST_CANNOT_BE_ADMIN, named, and nothing is shared" {
            val f = Fixture()
            every { f.permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any()) } returns
                mapOf(outsider.id.toString() to PermissionRelation.MEMBER)

            val refusal = refusalOf { f.service.share(f.request(byId(alice), byId(outsider, PermissionRelation.ADMIN))) }

            refusal.reason shouldBe CaseShareRefusal.GUEST_CANNOT_BE_ADMIN
            refusal.message shouldContain outsider.externalId
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "ADMIN for a super-admin without a namespace role is not refused: a super-admin is never a guest" {
            val f = Fixture()
            val superAdmin = user("root@example.com").copy(isAdmin = true)
            every { f.userService.findByIds(any<Collection<UUID>>()) } answers {
                listOf(caller, alice, bob, outsider, superAdmin).filter { it.id in firstArg<Collection<UUID>>() }
            }
            every { f.permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any()) } returns
                mapOf(superAdmin.id.toString() to PermissionRelation.MEMBER)

            f.service.share(f.request(byId(superAdmin, PermissionRelation.ADMIN)))

            f.applied.single() shouldBe listOf(superAdmin.id.toString() to PermissionRelation.ADMIN)
        }

        "the returned members flag the guests of the case" {
            val f = Fixture()
            every { f.permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any()) } returns
                mapOf(outsider.id.toString() to PermissionRelation.MEMBER)

            val result = f.service.share(f.request(byId(alice), byId(outsider)))

            result.associate { it.id to it.guest } shouldBe mapOf(alice.id to false, outsider.id to true)
        }

        // -------------------------------------------------------------------------
        // Happy path
        // -------------------------------------------------------------------------

        "shares once, with the given roles, and returns the resolved members of the case" {
            val f = Fixture()

            val result = f.service.share(f.request(byId(alice), byId(bob, PermissionRelation.ADMIN)))

            verify(exactly = 1) { f.permissionService.applyShareBatch(EntityType.CASE, caseId.toString(), any()) }
            f.applied.single() shouldBe
                listOf(
                    alice.id.toString() to PermissionRelation.MEMBER,
                    bob.id.toString() to PermissionRelation.ADMIN,
                )
            result.map { it.id to it.role }.toSet() shouldBe setOf(alice.id to "MEMBER", bob.id to "ADMIN")
        }

        "a user given by externalId is resolved to their id" {
            val f = Fixture()

            f.service.share(f.request(byExternalId(alice, PermissionRelation.ADMIN)))

            f.applied.single() shouldBe listOf(alice.id.toString() to PermissionRelation.ADMIN)
        }

        // -------------------------------------------------------------------------
        // Notifications of the users newly added
        // -------------------------------------------------------------------------

        "the users newly added are notified, with their role and the caller as initiator" {
            val f = Fixture()

            f.service.share(f.request(byId(alice), byId(bob, PermissionRelation.ADMIN)))

            verify(exactly = 1) {
                f.caseAddedNotifier.notifyAdded(
                    any(),
                    caller,
                    mapOf(alice.id to PermissionRelation.MEMBER, bob.id to PermissionRelation.ADMIN),
                    any(),
                )
            }
        }

        "a user already on the case is not notified: a role change is not an addition" {
            val f = Fixture()
            every { f.permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any()) } returns
                mapOf(alice.id.toString() to PermissionRelation.MEMBER)

            f.service.share(f.request(byId(alice, PermissionRelation.ADMIN), byId(bob)))

            verify(exactly = 1) {
                f.caseAddedNotifier.notifyAdded(any(), caller, mapOf(bob.id to PermissionRelation.MEMBER), any())
            }
        }

        "nobody is notified when everybody was already on the case" {
            val f = Fixture()
            every { f.permissionService.listRelationsForUsers(EntityType.CASE, caseId.toString(), any()) } returns
                mapOf(alice.id.toString() to PermissionRelation.MEMBER)

            f.service.share(f.request(byId(alice, PermissionRelation.ADMIN)))

            verify(exactly = 0) { f.caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        "a refused share notifies nobody" {
            val f = Fixture()

            refusalOf { f.service.share(f.request(byId(alice), byId(outsider))) }

            verify(exactly = 0) { f.caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        "a failing notification does not fail the share" {
            val f = Fixture()
            every { f.caseAddedNotifier.notifyAdded(any(), any(), any(), any()) } throws IllegalStateException("inbox down")

            val result = f.service.share(f.request(byId(alice)))

            result.map { it.id } shouldBe listOf(alice.id)
        }

        "a user given twice, as MEMBER and as ADMIN, gets ADMIN, once, whichever way they are designated" {
            val f = Fixture()

            f.service.share(
                f.request(
                    byId(alice, PermissionRelation.MEMBER),
                    byExternalId(alice, PermissionRelation.ADMIN),
                    byId(alice, PermissionRelation.MEMBER),
                ),
            )

            f.applied.single() shouldBe listOf(alice.id.toString() to PermissionRelation.ADMIN)
        }
    })
