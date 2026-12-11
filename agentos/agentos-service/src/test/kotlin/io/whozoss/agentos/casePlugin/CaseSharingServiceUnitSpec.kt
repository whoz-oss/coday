package io.whozoss.agentos.casePlugin

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseAddedNotifier
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.time.Clock
import java.util.UUID

/**
 * Unit tests for [CaseSharingService], driven through [CaseSharingService.share]. Each test runs against a small
 * world (`Fixture`): a calling user who may write the case, a case of the caller's namespace, two other users
 * (`alice`, `bob`) who belong to the namespace and hold nothing on the case, and `outsider`, who belongs to no
 * namespace. The call runs in `runCaseId`, whose history is empty unless a test sets it. A test changes only what it
 * is about.
 */
class CaseSharingServiceUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()
        val runCaseId: UUID = UUID.randomUUID()
        val questionId: UUID = UUID.randomUUID()
        val mapper = jacksonObjectMapper()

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
            val caseEventService = mockk<CaseEventService>()

            /** The current time of the service's clock, in epoch millis: a test moves it to age a confirmation. */
            var nowMillis = 1_700_000_000_000L
            val clock = mockk<Clock>().also { every { it.millis() } answers { nowMillis } }
            val service = CaseSharingService(caseRepository, permissionService, userService, caseAddedNotifier, caseEventService, clock)

            /** The case the tool runs in, null outside a live case. */
            var runCase: UUID? = runCaseId

            /** What `applyShareBatch` received, and what `listUsersWithPermission` answers after it. */
            val applied = mutableListOf<List<Pair<String, PermissionRelation?>>>()
            var admins = listOf<String>()
            var members = listOf<String>()

            init {
                every { permissionService.hasPermission(caller.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
                every { caseRepository.findByIds(listOf(caseId)) } returns
                    listOf(Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId, title = "Shared plan"))
                every { caseEventService.findByParent(runCaseId) } returns emptyList()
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
                    runCaseId = runCase,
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

        fun confirmationOf(share: () -> Any): CaseGuestConfirmationRequiredException =
            shouldThrow<CaseGuestConfirmationRequiredException> { share() }

        fun actor(user: User) = Actor(id = user.id.toString(), displayName = user.externalId, role = ActorRole.USER)

        /**
         * Puts in the history of the run case what a guest share leaves there: the `ShareCase` response carrying the
         * frozen proposal, the question it announces and, unless [withAnswer] is false, an answer. Each parameter
         * changes one thing a confirmation depends on, to show it is checked. [after] is appended last. Returns the
         * proposal.
         */
        fun guestHistory(
            f: Fixture,
            answer: String = "Share with guest",
            answeredBy: User = caller,
            askedTo: UUID? = caller.id,
            withAnswer: Boolean = true,
            toolName: String = "CASE__ShareCase",
            proposedCase: UUID = caseId,
            proposedBy: UUID = caller.id,
            schema: String = GUEST_SHARE_SCHEMA,
            entries: List<Pair<User, PermissionRelation>> = listOf(alice to PermissionRelation.MEMBER, outsider to PermissionRelation.MEMBER),
            createdAt: Long = f.nowMillis,
            after: List<CaseEvent> = emptyList(),
        ): CaseGuestShareProposal {
            val proposal =
                CaseGuestShareProposal(
                    schema = schema,
                    questionId = questionId,
                    caseId = proposedCase,
                    askedInCaseId = runCaseId,
                    callerUserId = proposedBy,
                    entries = entries.map { (user, role) -> CaseGuestShareEntry(user.id, role.name) },
                    guestUserIds = listOf(outsider.id),
                    createdAtEpochMillis = createdAt,
                )
            val events =
                listOfNotNull(
                    ToolResponseEvent(
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        toolRequestId = "req-1",
                        toolName = toolName,
                        output = MessageContent.Text("Waiting for the user's answer."),
                        structuredOutput = mapper.valueToTree(proposal),
                    ),
                    QuestionEvent(
                        metadata = EntityMetadata(id = questionId),
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        agentId = UUID.randomUUID(),
                        agentName = "Helper",
                        question = "Share?",
                        userId = askedTo,
                    ),
                    AnswerEvent(
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        questionId = questionId,
                        actor = actor(answeredBy),
                        answer = answer,
                    ).takeIf { withAnswer },
                ) + after
            every { f.caseEventService.findByParent(runCaseId) } returns events
            return proposal
        }

        fun userMessage(
            user: User,
            startsAgentTurn: Boolean = true,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = runCaseId,
            actor = actor(user),
            content = listOf(MessageContent.Text("hello")),
            startsAgentTurn = startsAgentTurn,
        )

        fun shareResponse(success: Boolean = true) =
            ToolResponseEvent(
                namespaceId = namespaceId,
                caseId = runCaseId,
                toolRequestId = "req-2",
                toolName = "CASE__ShareCase",
                output = MessageContent.Text("done"),
                success = success,
            )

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

        "an invitee outside the namespace, without confirmation, raises CaseGuestConfirmationRequiredException, and nothing is written" {
            val f = Fixture()

            val confirmation = confirmationOf { f.service.share(f.request(byId(alice), byId(outsider))) }

            val proposal = confirmation.proposal
            proposal.schema shouldBe GUEST_SHARE_SCHEMA
            proposal.caseId shouldBe caseId
            proposal.askedInCaseId shouldBe runCaseId
            proposal.callerUserId shouldBe caller.id
            proposal.entries.toSet() shouldBe
                setOf(
                    CaseGuestShareEntry(alice.id, "MEMBER"),
                    CaseGuestShareEntry(outsider.id, "MEMBER"),
                )
            proposal.guestUserIds shouldBe listOf(outsider.id)
            proposal.createdAtEpochMillis shouldBe f.nowMillis
            confirmation.question shouldContain "Shared plan"
            confirmation.question shouldContain caseId.toString()
            confirmation.question shouldContain outsider.email
            confirmation.question shouldContain "Not a member"
            confirmation.question shouldContain "namespace files"
            confirmation.question shouldContain "before you share it or after"
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
            verify(exactly = 0) { f.caseAddedNotifier.notifyAdded(any(), any(), any(), any()) }
        }

        "the warning names the guests with their name and email when they have one, and says 'Not members' for several" {
            val f = Fixture()
            val named = outsider.copy(firstname = "Olivia", lastname = "Out")
            val other = user("other@example.com")
            every { f.userService.findByIds(any<Collection<UUID>>()) } answers {
                listOf(caller, alice, bob, named, other).filter { it.id in firstArg<Collection<UUID>>() }
            }
            every { f.permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any()) } answers {
                thirdArg<Collection<String>>()
                    .filter { it != outsider.id.toString() && it != other.id.toString() }
                    .associateWith { PermissionRelation.MEMBER }
            }

            val question = confirmationOf { f.service.share(f.request(byId(named), byId(other))) }.question

            question shouldContain "Olivia Out <outsider@example.com>"
            question shouldContain "other@example.com"
            question shouldContain "Not members"
        }

        "an invitee outside the namespace asked as ADMIN is GUEST_CANNOT_BE_ADMIN, before any warning and any history read" {
            val f = Fixture()

            val refusal = refusalOf { f.service.share(f.request(byId(alice), byId(outsider, PermissionRelation.ADMIN))) }

            refusal.reason shouldBe CaseShareRefusal.GUEST_CANNOT_BE_ADMIN
            refusal.message shouldContain outsider.externalId
            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "an invitee outside the namespace, in a call that runs outside any case, is NOT_IN_NAMESPACE, named, and nothing is shared" {
            val f = Fixture()
            f.runCase = null

            val refusal = refusalOf { f.service.share(f.request(byId(alice), byId(outsider))) }

            refusal.reason shouldBe CaseShareRefusal.NOT_IN_NAMESPACE
            refusal.message shouldContain outsider.externalId
            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "a share to namespace members only never reads the history of the run case" {
            val f = Fixture()

            f.service.share(f.request(byId(alice), byId(bob)))

            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "a share confirmed by the requester applies every entry in one batch, and flags the guest" {
            val f = Fixture()
            guestHistory(f, answer = "  share WITH guest ")

            val result = f.service.share(f.request(byId(alice), byId(outsider)))

            verify(exactly = 1) { f.permissionService.applyShareBatch(EntityType.CASE, caseId.toString(), any()) }
            f.applied.single().toSet() shouldBe
                setOf(
                    alice.id.toString() to PermissionRelation.MEMBER,
                    outsider.id.toString() to PermissionRelation.MEMBER,
                )
            result.associate { it.id to it.guest } shouldBe mapOf(alice.id to false, outsider.id to true)
            verify(exactly = 1) { f.caseAddedNotifier.notifyAdded(any(), caller, any(), any()) }
        }

        "a share declined by the requester is GUEST_SHARE_DECLINED, named, and nothing is shared" {
            val f = Fixture()
            guestHistory(f, answer = "Cancel")

            val refusal = refusalOf { f.service.share(f.request(byId(alice), byId(outsider))) }

            refusal.reason shouldBe CaseShareRefusal.GUEST_SHARE_DECLINED
            refusal.message shouldContain outsider.externalId
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "any answer other than 'Share with guest' declines the share" {
            val f = Fixture()
            guestHistory(f, answer = "yes, go ahead")

            refusalOf { f.service.share(f.request(byId(alice), byId(outsider))) }.reason shouldBe CaseShareRefusal.GUEST_SHARE_DECLINED

            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "a confirmation that does not hold asks again, and nothing is written" {
            fun scenario(
                name: String,
                setup: (Fixture) -> Unit,
            ) = name to setup
            val scenarios =
                listOf(
                    scenario("no answer") { f -> guestHistory(f, withAnswer = false) },
                    scenario("the answer comes from another user") { f -> guestHistory(f, answeredBy = bob) },
                    scenario("the question is addressed to another user") { f -> guestHistory(f, askedTo = bob.id) },
                    scenario("the question is addressed to nobody") { f -> guestHistory(f, askedTo = null) },
                    scenario("the requester wrote a message that starts an agent turn after the answer") { f ->
                        guestHistory(f, after = listOf(userMessage(caller)))
                    },
                    scenario("a successful ShareCase response comes after the answer: the confirmation was used") { f ->
                        guestHistory(f, after = listOf(shareResponse()))
                    },
                    scenario("the confirmation is older than 30 minutes") { f ->
                        guestHistory(f)
                        f.nowMillis += CaseSharingService.GUEST_CONFIRMATION_TTL.toMillis() + 1
                    },
                    scenario("the entries differ by a role") { f ->
                        guestHistory(f, entries = listOf(alice to PermissionRelation.ADMIN, outsider to PermissionRelation.MEMBER))
                    },
                    scenario("the proposal has a user more") { f ->
                        guestHistory(
                            f,
                            entries =
                                listOf(
                                    alice to PermissionRelation.MEMBER,
                                    outsider to PermissionRelation.MEMBER,
                                    bob to PermissionRelation.MEMBER,
                                ),
                        )
                    },
                    scenario("the proposal has a user less") { f ->
                        guestHistory(f, entries = listOf(outsider to PermissionRelation.MEMBER))
                    },
                    scenario("the proposal is for another case") { f -> guestHistory(f, proposedCase = UUID.randomUUID()) },
                    scenario("the proposal is for another caller") { f -> guestHistory(f, proposedBy = bob.id) },
                    scenario("the structured output has another schema") { f -> guestHistory(f, schema = "other/v1") },
                    scenario("the response is another tool's") { f -> guestHistory(f, toolName = "CASE__ReadCase") },
                )

            scenarios.forEach { (name, setup) ->
                withClue(name) {
                    val f = Fixture()
                    setup(f)

                    confirmationOf { f.service.share(f.request(byId(alice), byId(outsider))) }

                    verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
                }
            }
        }

        "a confirmation still holds after a message that does not start an agent turn, and just inside 30 minutes" {
            val f = Fixture()
            guestHistory(f, after = listOf(userMessage(bob, startsAgentTurn = false), shareResponse(success = false)))
            f.nowMillis += CaseSharingService.GUEST_CONFIRMATION_TTL.toMillis()

            f.service.share(f.request(byId(alice), byId(outsider)))

            verify(exactly = 1) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "a confirmation for a bare ShareCase tool name is accepted too" {
            val f = Fixture()
            guestHistory(f, toolName = "ShareCase")

            f.service.share(f.request(byId(alice), byId(outsider)))

            verify(exactly = 1) { f.permissionService.applyShareBatch(any(), any(), any()) }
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

        "a refused share notifies nobody, and neither does a share waiting for its confirmation" {
            val f = Fixture()

            refusalOf { f.service.share(f.request(byId(caller))) }
            confirmationOf { f.service.share(f.request(byId(alice), byId(outsider))) }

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

        // -------------------------------------------------------------------------
        // Project cases
        // -------------------------------------------------------------------------

        /** The case of the fixture moved into a project that only [inProject] holds a relation on. */
        fun projectFixture(vararg inProject: User): Fixture {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            every { f.caseRepository.findByIds(listOf(caseId)) } returns
                listOf(Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId, title = "Shared plan", projectId = projectId))
            every { f.permissionService.listRelationsForUsers(EntityType.PROJECT, projectId.toString(), any()) } answers {
                thirdArg<Collection<String>>()
                    .filter { id -> inProject.any { it.id.toString() == id } }
                    .associateWith { PermissionRelation.MEMBER }
            }
            return f
        }

        "in a project case, a member of the project is added" {
            val f = projectFixture(alice)

            f.service.share(f.request(byId(alice)))

            f.applied.single() shouldBe listOf(alice.id.toString() to PermissionRelation.MEMBER)
        }

        "in a project case, a user of the namespace who is not in the project is refused NOT_IN_PROJECT, and nothing is shared" {
            val f = projectFixture(alice)

            val refusal = refusalOf { f.service.share(f.request(byId(alice), byId(bob))) }

            refusal.reason shouldBe CaseShareRefusal.NOT_IN_PROJECT
            refusal.message shouldContain bob.externalId
            refusal.message shouldNotContain alice.externalId
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "in a project case, a guest of the namespace is refused NOT_IN_PROJECT and no confirmation is asked" {
            val f = projectFixture(alice)

            val refusal = refusalOf { f.service.share(f.request(byId(outsider))) }

            refusal.reason shouldBe CaseShareRefusal.NOT_IN_PROJECT
            verify(exactly = 0) { f.permissionService.applyShareBatch(any(), any(), any()) }
        }

        "a namespace-level case is shared exactly as before: nobody is asked for a project" {
            val f = Fixture()

            f.service.share(f.request(byId(alice), byId(bob)))

            verify(exactly = 0) { f.permissionService.listRelationsForUsers(EntityType.PROJECT, any(), any()) }
            f.applied.single().map { it.first }.toSet() shouldBe setOf(alice.id.toString(), bob.id.toString())
        }
    })
