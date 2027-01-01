package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseAudience
import io.whozoss.agentos.caseFlow.CaseDestination
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [CaseToolService]: the guards the read side of the `CASE` tools applies, in the order it applies
 * them. The permission comes first, like `@PreAuthorize` on the REST path, so a caller without Case READ never
 * triggers a read of the repository. Mocked collaborators, no Spring context.
 *
 * 1. anonymous call (userId null): not found, nothing is consulted
 * 2. permission denied: not found, the repository is never read
 * 3. case not found: not found
 * 4. namespace mismatch: not found
 * 5. the audience of the current case: refused when some of its readers cannot read the case
 * 6. permission granted, same namespace, audience accepted: the events
 */
class CaseToolServiceUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val otherNamespaceId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()

        fun buildCase(
            id: UUID = UUID.randomUUID(),
            ns: UUID = namespaceId,
        ) = Case(
            metadata = EntityMetadata(id = id),
            namespaceId = ns,
            status = CaseStatus.IDLE,
            title = "Test case",
        )

        /** An audience that accepts every source, or only the sources of [acceptedIds]. */
        fun audienceAccepting(acceptedIds: Set<UUID>? = null): CaseAudience =
            mockk<CaseAudience>().also { audience ->
                every { audience.destinationOfCaseId(any()) } returns
                    object : CaseDestination {
                        override fun accepts(source: Case) = acceptedIds == null || source.id in acceptedIds
                    }
            }

        /** The events of a lookup that found them, null for any refusal. */
        fun CaseLookup<List<CaseEvent>>.events(): List<CaseEvent>? = (this as? CaseLookup.Found)?.value

        /** The card of a lookup that found it, null for any refusal. */
        fun CaseLookup<CaseCard>.card(): CaseCard? = (this as? CaseLookup.Found)?.value

        /** A world where [case] is the only case, and [canRead] answers the Case READ check of [userId]. */
        class Fixture(
            val case: Case? = null,
            canRead: Boolean = true,
            audience: CaseAudience = audienceAccepting(),
        ) {
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            val permissionService = mockk<PermissionService>()
            val service = CaseToolService(caseRepository, caseEventService, permissionService, audience)

            init {
                every { permissionService.hasPermission(any(), EntityType.CASE, any(), Action.READ) } returns canRead
                every { caseRepository.findByIds(any<Collection<UUID>>()) } answers {
                    listOfNotNull(case?.takeIf { it.id in firstArg<Collection<UUID>>() })
                }
                every { caseEventService.findByParent(any()) } returns emptyList()
            }
        }

        "is not found, without consulting anything, when the call is anonymous" {
            val f = Fixture(case = buildCase())

            f.service.findCaseEvents(f.case!!.id, namespaceId, userId = null, currentCaseId = null) shouldBe CaseLookup.NotFound

            verify(exactly = 0) { f.permissionService.hasPermission(any(), any(), any(), any()) }
            verify(exactly = 0) { f.caseRepository.findByIds(any<Collection<UUID>>()) }
        }

        "is not found, and never reads the repository, when the caller lacks Case READ" {
            val f = Fixture(case = buildCase(), canRead = false)

            f.service.findCaseEvents(f.case!!.id, namespaceId, userId, null) shouldBe CaseLookup.NotFound

            verify(exactly = 1) {
                f.permissionService.hasPermission(userId.toString(), EntityType.CASE, f.case.id.toString(), Action.READ)
            }
            verify(exactly = 0) { f.caseRepository.findByIds(any<Collection<UUID>>()) }
            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "is not found when the case does not exist, even for a caller that holds the permission" {
            val f = Fixture(case = null, canRead = true)

            f.service.findCaseEvents(UUID.randomUUID(), namespaceId, userId, null) shouldBe CaseLookup.NotFound

            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "is not found when the case belongs to a different namespace, after the permission was consulted" {
            val f = Fixture(case = buildCase(ns = otherNamespaceId), canRead = true)

            f.service.findCaseEvents(f.case!!.id, namespaceId, userId, null) shouldBe CaseLookup.NotFound

            verify(exactly = 1) {
                f.permissionService.hasPermission(userId.toString(), EntityType.CASE, f.case.id.toString(), Action.READ)
            }
            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "returns the events when the caller holds Case READ and the case is in the namespace" {
            val f = Fixture(case = buildCase(), canRead = true)

            val events = f.service.findCaseEvents(f.case!!.id, namespaceId, userId, null).events()

            events.shouldNotBeNull() shouldBe emptyList()
            verify(exactly = 1) {
                f.permissionService.hasPermission(userId.toString(), EntityType.CASE, f.case.id.toString(), Action.READ)
            }
            verify(exactly = 1) { f.caseEventService.findByParent(f.case.id) }
        }

        // -------------------------------------------------------------------------
        // The audience of the current case
        // -------------------------------------------------------------------------

        "is refused, and the events are never read, when the audience of the current case does not accept the case" {
            val case = buildCase()
            val current = UUID.randomUUID()
            val f = Fixture(case = case, audience = audienceAccepting(acceptedIds = emptySet()))

            f.service.findCaseEvents(case.id, namespaceId, userId, current) shouldBe CaseLookup.AudienceRefused

            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "is refused with the audience of the current case, which is the one the service asks for" {
            val case = buildCase()
            val current = UUID.randomUUID()
            val audience = audienceAccepting()
            val f = Fixture(case = case, audience = audience)

            f.service.findCaseEvents(case.id, namespaceId, userId, current).events().shouldNotBeNull()

            verify(exactly = 1) { audience.destinationOfCaseId(current) }
        }

        "a case the caller cannot read is not found, never refused by the audience: the audience is not even asked" {
            val audience = audienceAccepting(acceptedIds = emptySet())
            val f = Fixture(case = buildCase(), canRead = false, audience = audience)

            f.service.findCaseEvents(f.case!!.id, namespaceId, userId, UUID.randomUUID()) shouldBe CaseLookup.NotFound

            verify(exactly = 0) { audience.destinationOfCaseId(any()) }
        }

        // -------------------------------------------------------------------------
        // findCaseCard
        // -------------------------------------------------------------------------

        val t0: Instant = Instant.parse("2026-01-01T00:00:00Z")

        fun treeCase(
            id: UUID = UUID.randomUUID(),
            parent: UUID? = null,
            ns: UUID = namespaceId,
            created: Instant = t0,
        ) = Case(
            metadata = EntityMetadata(id = id, created = created),
            namespaceId = ns,
            status = CaseStatus.IDLE,
            title = "Case $id",
            parentCaseId = parent,
        )

        /** A world of several cases, where only the ids in [unreadable] fail the Case READ check. */
        class CardFixture(
            cases: List<Case>,
            val unreadable: Set<UUID> = emptySet(),
            val lastMessages: Map<UUID, Instant> = emptyMap(),
            audience: CaseAudience = audienceAccepting(),
        ) {
            val byId = cases.associateBy { it.id }
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            val permissionService = mockk<PermissionService>()
            val service = CaseToolService(caseRepository, caseEventService, permissionService, audience)

            init {
                every { permissionService.hasPermission(any(), EntityType.CASE, any(), Action.READ) } answers {
                    UUID.fromString(thirdArg()) !in unreadable
                }
                every { caseRepository.findByIds(any<Collection<UUID>>()) } answers {
                    firstArg<Collection<UUID>>().mapNotNull { byId[it] }
                }
                every { caseRepository.findActiveByParentCaseId(any()) } answers {
                    byId.values.filter { it.parentCaseId == firstArg<UUID>() }
                }
                every { caseEventService.findLastMessageTimestamps(any()) } answers {
                    lastMessages.filterKeys { it in firstArg<Collection<UUID>>() }
                }
            }
        }

        "findCaseCard of a root case gives its readable children only, counts them, and has no parent nor root" {
            val root = treeCase()
            val readable = treeCase(parent = root.id)
            val hidden = treeCase(parent = root.id)
            val f = CardFixture(listOf(root, readable, hidden), unreadable = setOf(hidden.id))

            val card = f.service.findCaseCard(root.id, namespaceId, userId, currentCaseId = null).card().shouldNotBeNull()

            card.case shouldBe root
            card.parent.shouldBeNull()
            card.root.shouldBeNull()
            card.children.map { it.case.id } shouldBe listOf(readable.id)
            card.childrenTotal shouldBe 1
            card.isCurrent shouldBe false
        }

        "findCaseCard orders the children by last activity, the creation date when they have no message" {
            val root = treeCase()
            val quiet = treeCase(parent = root.id, created = t0.plusSeconds(500))
            val recent = treeCase(parent = root.id, created = t0.plusSeconds(10))
            val older = treeCase(parent = root.id, created = t0.plusSeconds(20))
            val f =
                CardFixture(
                    listOf(root, quiet, recent, older),
                    lastMessages = mapOf(recent.id to t0.plusSeconds(900), older.id to t0.plusSeconds(100)),
                )

            val card = f.service.findCaseCard(root.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.children.map { it.case.id } shouldBe listOf(recent.id, quiet.id, older.id)
            card.children.first().lastMessageAt shouldBe t0.plusSeconds(900)
        }

        "findCaseCard caps the children at 20 and counts all the readable ones" {
            val root = treeCase()
            val children = (1..25).map { treeCase(parent = root.id, created = t0.plusSeconds(it.toLong())) }
            val f = CardFixture(listOf(root) + children)

            val card = f.service.findCaseCard(root.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.children.size shouldBe CaseToolService.MAX_CHILDREN
            card.childrenTotal shouldBe 25
        }

        "findCaseCard of a sub-case of depth 2 gives the parent and the root when readable" {
            val root = treeCase()
            val middle = treeCase(parent = root.id)
            val leaf = treeCase(parent = middle.id)
            val f = CardFixture(listOf(root, middle, leaf))

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.parent shouldBe middle
            card.root shouldBe root
        }

        "findCaseCard of a direct sub-case gives the parent and no separate root" {
            val root = treeCase()
            val child = treeCase(parent = root.id)
            val f = CardFixture(listOf(root, child))

            val card = f.service.findCaseCard(child.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.parent shouldBe root
            card.root.shouldBeNull()
        }

        "findCaseCard hides a parent and a root that the caller cannot read" {
            val root = treeCase()
            val middle = treeCase(parent = root.id)
            val leaf = treeCase(parent = middle.id)
            val f = CardFixture(listOf(root, middle, leaf), unreadable = setOf(middle.id, root.id))

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.parent.shouldBeNull()
            card.root.shouldBeNull()
        }

        "findCaseCard gives the root when readable even if the parent is not" {
            val root = treeCase()
            val middle = treeCase(parent = root.id)
            val leaf = treeCase(parent = middle.id)
            val f = CardFixture(listOf(root, middle, leaf), unreadable = setOf(middle.id))

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.parent.shouldBeNull()
            card.root shouldBe root
        }

        "findCaseCard hides a parent of another namespace" {
            val foreign = treeCase(ns = otherNamespaceId)
            val child = treeCase(parent = foreign.id)
            val f = CardFixture(listOf(foreign, child))

            f.service.findCaseCard(child.id, namespaceId, userId, null).card().shouldNotBeNull().parent.shouldBeNull()
        }

        "findCaseCard flags the current case" {
            val case = treeCase()
            val f = CardFixture(listOf(case))

            f.service.findCaseCard(case.id, namespaceId, userId, currentCaseId = case.id).card().shouldNotBeNull().isCurrent shouldBe true
            f.service.findCaseCard(case.id, namespaceId, userId, currentCaseId = UUID.randomUUID()).card().shouldNotBeNull().isCurrent shouldBe false
        }

        "findCaseCard gives the same not found for an anonymous call, a missing case, another namespace and no READ" {
            val unreadableCase = treeCase()
            val foreign = treeCase(ns = otherNamespaceId)
            val f = CardFixture(listOf(unreadableCase, foreign), unreadable = setOf(unreadableCase.id))

            f.service.findCaseCard(unreadableCase.id, namespaceId, null, null) shouldBe CaseLookup.NotFound
            f.service.findCaseCard(UUID.randomUUID(), namespaceId, userId, null) shouldBe CaseLookup.NotFound
            f.service.findCaseCard(foreign.id, namespaceId, userId, null) shouldBe CaseLookup.NotFound
            f.service.findCaseCard(unreadableCase.id, namespaceId, userId, null) shouldBe CaseLookup.NotFound
        }

        "findCaseCard checks the permission before it reads the repository, and never reads it without READ" {
            val case = treeCase()
            val f = CardFixture(listOf(case), unreadable = setOf(case.id))

            f.service.findCaseCard(case.id, namespaceId, userId, null) shouldBe CaseLookup.NotFound

            verify(exactly = 1) { f.permissionService.hasPermission(userId.toString(), EntityType.CASE, case.id.toString(), Action.READ) }
            verify(exactly = 0) { f.caseRepository.findByIds(any<Collection<UUID>>()) }
            verify(exactly = 0) { f.caseRepository.findActiveByParentCaseId(any()) }
        }

        "findCaseCard stops at a cycle of parents" {
            val aId = UUID.randomUUID()
            val bId = UUID.randomUUID()
            val a = treeCase(id = aId, parent = bId)
            val b = treeCase(id = bId, parent = aId)
            val f = CardFixture(listOf(a, b))

            val card = f.service.findCaseCard(aId, namespaceId, userId, null).card().shouldNotBeNull()

            card.parent shouldBe b
            card.root.shouldBeNull()
        }

        "findCaseCard walks at most 10 levels up" {
            val chain = mutableListOf(treeCase())
            repeat(14) { chain += treeCase(parent = chain.last().id) }
            val f = CardFixture(chain)
            val leaf = chain.last()

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.parent shouldBe chain[chain.size - 2]
            // The 10th ancestor of the leaf, not the real root.
            card.root shouldBe chain[chain.size - 1 - CaseToolService.MAX_HOPS]
        }

        "findCaseCard of a case without children has an empty list" {
            val case = treeCase()
            val f = CardFixture(listOf(case))

            val card = f.service.findCaseCard(case.id, namespaceId, userId, null).card().shouldNotBeNull()

            card.children.shouldBeEmpty()
            card.childrenTotal shouldBe 0
            card.lastActivity shouldBe case.metadata.created
        }

        // -------------------------------------------------------------------------
        // findCaseCard and the audience of the current case
        // -------------------------------------------------------------------------

        "findCaseCard is refused when the audience of the current case does not accept the case" {
            val case = treeCase()
            val f = CardFixture(listOf(case), audience = audienceAccepting(acceptedIds = emptySet()))

            f.service.findCaseCard(case.id, namespaceId, userId, UUID.randomUUID()).shouldBeInstanceOf<CaseLookup.AudienceRefused>()

            verify(exactly = 0) { f.caseRepository.findActiveByParentCaseId(any()) }
        }

        "findCaseCard leaves out, and does not count, the parent, the root and the children that the audience refuses" {
            val root = treeCase()
            val middle = treeCase(parent = root.id)
            val leaf = treeCase(parent = middle.id)
            val shown = treeCase(parent = leaf.id)
            val refused = treeCase(parent = leaf.id)
            val f = CardFixture(listOf(root, middle, leaf, shown, refused), audience = audienceAccepting(setOf(leaf.id, shown.id)))

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, UUID.randomUUID()).card().shouldNotBeNull()

            card.parent.shouldBeNull()
            card.root.shouldBeNull()
            card.children.map { it.case.id } shouldBe listOf(shown.id)
            card.childrenTotal shouldBe 1
        }
    })
