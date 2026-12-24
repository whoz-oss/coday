package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectRepository
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [CaseToolService]: the guards the read side of the `CASE` tools applies, in the order it applies
 * them. The permission comes first, like `@PreAuthorize` on the REST path, so a caller without Case READ never
 * triggers a read of the repository. Mocked collaborators, no Spring context.
 *
 * 1. anonymous call (userId null): null, nothing is consulted
 * 2. permission denied: null, the repository is never read
 * 3. case not found: null
 * 4. namespace mismatch: null
 * 5. permission granted, same namespace: the events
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

        /** A world where [case] is the only case, and [canRead] answers the Case READ check of [userId]. */
        class Fixture(
            val case: Case? = null,
            canRead: Boolean = true,
        ) {
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            val permissionService = mockk<PermissionService>()
            val projectRepository = mockk<ProjectRepository>()
            val service = CaseToolService(caseRepository, caseEventService, permissionService, projectRepository)

            init {
                every { permissionService.hasPermission(any(), EntityType.CASE, any(), Action.READ) } returns canRead
                every { caseRepository.findByIds(any<Collection<UUID>>()) } answers {
                    listOfNotNull(case?.takeIf { it.id in firstArg<Collection<UUID>>() })
                }
                every { caseEventService.findByParent(any()) } returns emptyList()
            }
        }

        "returns null without consulting anything when the call is anonymous" {
            val f = Fixture(case = buildCase())

            f.service.findCaseEvents(f.case!!.id, namespaceId, userId = null).shouldBeNull()

            verify(exactly = 0) { f.permissionService.hasPermission(any(), any(), any(), any()) }
            verify(exactly = 0) { f.caseRepository.findByIds(any<Collection<UUID>>()) }
        }

        "returns null and never reads the repository when the caller lacks Case READ" {
            val f = Fixture(case = buildCase(), canRead = false)

            f.service.findCaseEvents(f.case!!.id, namespaceId, userId).shouldBeNull()

            verify(exactly = 1) {
                f.permissionService.hasPermission(userId.toString(), EntityType.CASE, f.case.id.toString(), Action.READ)
            }
            verify(exactly = 0) { f.caseRepository.findByIds(any<Collection<UUID>>()) }
            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "returns null when the case does not exist, even for a caller that holds the permission" {
            val f = Fixture(case = null, canRead = true)

            f.service.findCaseEvents(UUID.randomUUID(), namespaceId, userId).shouldBeNull()

            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "returns null when the case belongs to a different namespace, after the permission was consulted" {
            val f = Fixture(case = buildCase(ns = otherNamespaceId), canRead = true)

            f.service.findCaseEvents(f.case!!.id, namespaceId, userId).shouldBeNull()

            verify(exactly = 1) {
                f.permissionService.hasPermission(userId.toString(), EntityType.CASE, f.case.id.toString(), Action.READ)
            }
            verify(exactly = 0) { f.caseEventService.findByParent(any()) }
        }

        "returns the events when the caller holds Case READ and the case is in the namespace" {
            val f = Fixture(case = buildCase(), canRead = true)

            val events = f.service.findCaseEvents(f.case!!.id, namespaceId, userId)

            events.shouldNotBeNull() shouldBe emptyList()
            verify(exactly = 1) {
                f.permissionService.hasPermission(userId.toString(), EntityType.CASE, f.case.id.toString(), Action.READ)
            }
            verify(exactly = 1) { f.caseEventService.findByParent(f.case.id) }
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
        ) {
            val byId = cases.associateBy { it.id }
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            val permissionService = mockk<PermissionService>()
            val projectRepository = mockk<ProjectRepository>()
            val service = CaseToolService(caseRepository, caseEventService, permissionService, projectRepository)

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

            val card = f.service.findCaseCard(root.id, namespaceId, userId, currentCaseId = null).shouldNotBeNull()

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

            val card = f.service.findCaseCard(root.id, namespaceId, userId, null).shouldNotBeNull()

            card.children.map { it.case.id } shouldBe listOf(recent.id, quiet.id, older.id)
            card.children.first().lastMessageAt shouldBe t0.plusSeconds(900)
        }

        "findCaseCard caps the children at 20 and counts all the readable ones" {
            val root = treeCase()
            val children = (1..25).map { treeCase(parent = root.id, created = t0.plusSeconds(it.toLong())) }
            val f = CardFixture(listOf(root) + children)

            val card = f.service.findCaseCard(root.id, namespaceId, userId, null).shouldNotBeNull()

            card.children.size shouldBe CaseToolService.MAX_CHILDREN
            card.childrenTotal shouldBe 25
        }

        "findCaseCard of a sub-case of depth 2 gives the parent and the root when readable" {
            val root = treeCase()
            val middle = treeCase(parent = root.id)
            val leaf = treeCase(parent = middle.id)
            val f = CardFixture(listOf(root, middle, leaf))

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).shouldNotBeNull()

            card.parent shouldBe middle
            card.root shouldBe root
        }

        "findCaseCard of a direct sub-case gives the parent and no separate root" {
            val root = treeCase()
            val child = treeCase(parent = root.id)
            val f = CardFixture(listOf(root, child))

            val card = f.service.findCaseCard(child.id, namespaceId, userId, null).shouldNotBeNull()

            card.parent shouldBe root
            card.root.shouldBeNull()
        }

        "findCaseCard hides a parent and a root that the caller cannot read" {
            val root = treeCase()
            val middle = treeCase(parent = root.id)
            val leaf = treeCase(parent = middle.id)
            val f = CardFixture(listOf(root, middle, leaf), unreadable = setOf(middle.id, root.id))

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).shouldNotBeNull()

            card.parent.shouldBeNull()
            card.root.shouldBeNull()
        }

        "findCaseCard gives the root when readable even if the parent is not" {
            val root = treeCase()
            val middle = treeCase(parent = root.id)
            val leaf = treeCase(parent = middle.id)
            val f = CardFixture(listOf(root, middle, leaf), unreadable = setOf(middle.id))

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).shouldNotBeNull()

            card.parent.shouldBeNull()
            card.root shouldBe root
        }

        "findCaseCard hides a parent of another namespace" {
            val foreign = treeCase(ns = otherNamespaceId)
            val child = treeCase(parent = foreign.id)
            val f = CardFixture(listOf(foreign, child))

            f.service.findCaseCard(child.id, namespaceId, userId, null).shouldNotBeNull().parent.shouldBeNull()
        }

        "findCaseCard flags the current case" {
            val case = treeCase()
            val f = CardFixture(listOf(case))

            f.service.findCaseCard(case.id, namespaceId, userId, currentCaseId = case.id).shouldNotBeNull().isCurrent shouldBe true
            f.service.findCaseCard(case.id, namespaceId, userId, currentCaseId = UUID.randomUUID()).shouldNotBeNull().isCurrent shouldBe false
        }

        "findCaseCard gives the same null for an anonymous call, a missing case, another namespace and no READ" {
            val unreadableCase = treeCase()
            val foreign = treeCase(ns = otherNamespaceId)
            val f = CardFixture(listOf(unreadableCase, foreign), unreadable = setOf(unreadableCase.id))

            f.service.findCaseCard(unreadableCase.id, namespaceId, null, null).shouldBeNull()
            f.service.findCaseCard(UUID.randomUUID(), namespaceId, userId, null).shouldBeNull()
            f.service.findCaseCard(foreign.id, namespaceId, userId, null).shouldBeNull()
            f.service.findCaseCard(unreadableCase.id, namespaceId, userId, null).shouldBeNull()
        }

        "findCaseCard checks the permission before it reads the repository, and never reads it without READ" {
            val case = treeCase()
            val f = CardFixture(listOf(case), unreadable = setOf(case.id))

            f.service.findCaseCard(case.id, namespaceId, userId, null).shouldBeNull()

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

            val card = f.service.findCaseCard(aId, namespaceId, userId, null).shouldNotBeNull()

            card.parent shouldBe b
            card.root.shouldBeNull()
        }

        "findCaseCard walks at most 10 levels up" {
            val chain = mutableListOf(treeCase())
            repeat(14) { chain += treeCase(parent = chain.last().id) }
            val f = CardFixture(chain)
            val leaf = chain.last()

            val card = f.service.findCaseCard(leaf.id, namespaceId, userId, null).shouldNotBeNull()

            card.parent shouldBe chain[chain.size - 2]
            // The 10th ancestor of the leaf, not the real root.
            card.root shouldBe chain[chain.size - 1 - CaseToolService.MAX_HOPS]
        }

        "findCaseCard of a case without children has an empty list" {
            val case = treeCase()
            val f = CardFixture(listOf(case))

            val card = f.service.findCaseCard(case.id, namespaceId, userId, null).shouldNotBeNull()

            card.children.shouldBeEmpty()
            card.childrenTotal shouldBe 0
            card.lastActivity shouldBe case.metadata.created
        }

        // -------------------------------------------------------------------------
        // Project of a case
        // -------------------------------------------------------------------------

        "findCaseCard of a project case carries its project" {
            val project = Project(namespaceId = namespaceId, name = "Alpha")
            val case = treeCase().copy(projectId = project.id)
            val f = CardFixture(listOf(case))
            every { f.projectRepository.findByIds(any<Collection<UUID>>()) } returns listOf(project)

            val card = f.service.findCaseCard(case.id, namespaceId, userId, null).shouldNotBeNull()

            card.project shouldBe project
        }

        "findCaseCard of a namespace-level case has no project and never reads one" {
            val case = treeCase()
            val f = CardFixture(listOf(case))

            val card = f.service.findCaseCard(case.id, namespaceId, userId, null).shouldNotBeNull()

            card.project.shouldBeNull()
            verify(exactly = 0) { f.projectRepository.findByIds(any<Collection<UUID>>()) }
        }

        "findCurrentCaseProject gives the project of the case, null at the namespace level or when the case is missing" {
            val project = Project(namespaceId = namespaceId, name = "Alpha")
            val inProject = treeCase().copy(projectId = project.id)
            val atNamespace = treeCase()
            val f = CardFixture(listOf(inProject, atNamespace))
            every { f.projectRepository.findByIds(any<Collection<UUID>>()) } returns listOf(project)

            f.service.findCurrentCaseProject(inProject.id) shouldBe project
            f.service.findCurrentCaseProject(atNamespace.id).shouldBeNull()
            f.service.findCurrentCaseProject(UUID.randomUUID()).shouldBeNull()
        }
    })
