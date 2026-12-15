package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.InMemoryCaseRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [CaseHistoryService]: the scope (the cases the user may read), the folding of
 * the sub-cases into their root, the period, the post-filter on the text of the messages, the excerpts and the caps.
 */
class CaseHistoryServiceUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val t0: Instant = Instant.parse("2026-03-01T10:00:00Z")
        val speaker = Actor(id = "u1", displayName = "Alice", role = ActorRole.USER)
        val everything = CasePeriod()

        fun case(
            title: String = "A case",
            created: Instant = t0,
            parent: UUID? = null,
            summary: String? = null,
            id: UUID = UUID.randomUUID(),
        ) = Case(
            metadata = EntityMetadata(id = id, created = created),
            namespaceId = namespaceId,
            title = title,
            parentCaseId = parent,
            summary = summary,
        )

        fun message(
            caseId: UUID,
            at: Instant,
            text: String,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            timestamp = at,
            actor = speaker,
            content = listOf(MessageContent.Text(text)),
        )

        /**
         * The permission service: [namespaceAdmin] says whether the user is an ADMIN of the namespace (WRITE on it),
         * [refused] the cases for which Case READ is refused.
         */
        fun permissions(
            namespaceAdmin: Boolean = false,
            refused: Set<UUID> = emptySet(),
        ): PermissionService =
            mockk<PermissionService>().also { permission ->
                every { permission.hasPermission(any(), EntityType.NAMESPACE, any(), Action.WRITE) } returns namespaceAdmin
                every { permission.hasPermission(any(), EntityType.CASE, any(), Action.READ) } answers {
                    UUID.fromString(thirdArg<String>()) !in refused
                }
            }

        class World(
            permission: PermissionService = permissions(),
        ) {
            val cases = InMemoryCaseRepository()
            val events: CaseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = CaseHistoryService(cases, events, permission)

            fun add(case: Case) = case.also { cases.save(it) }

            fun say(
                case: Case,
                at: Instant,
                text: String,
            ) = message(case.id, at, text).also { events.create(it) }

            fun list(
                current: UUID? = null,
                period: CasePeriod = everything,
                text: String? = null,
                limit: Int = 50,
            ) = service.listCases(userId, namespaceId, current, period, text, limit)

            fun search(
                term: String,
                current: UUID? = null,
                period: CasePeriod = everything,
                limit: Int = 10,
            ) = service.searchCases(userId, namespaceId, current, period, term, limit)
        }

        // -------------------------------------------------------------------------
        // Scope
        // -------------------------------------------------------------------------

        "a user who is not an administrator of the namespace gets only the accessible cases, and the search receives only their ids" {
            val visible = case(title = "visible")
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            every { caseRepository.findAccessibleByUserInNamespace(userId, namespaceId) } returns listOf(visible)
            every { caseEventService.findLastMessageTimestamps(any()) } returns emptyMap()
            val searched = slot<Collection<UUID>>()
            every { caseEventService.searchMessages(capture(searched), any(), any()) } returns emptyList()
            val service = CaseHistoryService(caseRepository, caseEventService, permissions())

            service.listCases(userId, namespaceId, null, everything, null, 10).cases.map { it.case.id } shouldBe listOf(visible.id)
            service.searchCases(userId, namespaceId, null, everything, "anything", 10)

            searched.captured.toSet() shouldBe setOf(visible.id)
            verify(exactly = 0) { caseRepository.findByParent(any()) }
            verify(exactly = 0) { caseRepository.findConcerningUserInNamespace(any(), any()) }
        }

        "an administrator of the namespace gets every case of the namespace, and the search receives all their ids" {
            val mine = case(title = "mine")
            val someoneElses = case(title = "someone else's")
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            every { caseRepository.findByParent(namespaceId) } returns listOf(mine, someoneElses)
            every { caseEventService.findLastMessageTimestamps(any()) } returns emptyMap()
            val searched = slot<Collection<UUID>>()
            every { caseEventService.searchMessages(capture(searched), any(), any()) } returns emptyList()
            val permissions = permissions(namespaceAdmin = true)
            val service = CaseHistoryService(caseRepository, caseEventService, permissions)

            service.listCases(userId, namespaceId, null, everything, null, 10).cases.map { it.case.id }.toSet() shouldBe
                setOf(mine.id, someoneElses.id)
            service.searchCases(userId, namespaceId, null, everything, "anything", 10)

            searched.captured.toSet() shouldBe setOf(mine.id, someoneElses.id)
            verify { permissions.hasPermission(userId.toString(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE) }
            verify(exactly = 0) { caseRepository.findAccessibleByUserInNamespace(any(), any()) }
        }

        "a case whose READ is refused is left out of the list, even when the repository returned it" {
            val readable = case(title = "readable")
            val refused = case(title = "refused")
            val world = World(permissions(refused = setOf(refused.id)))
            world.add(readable)
            world.add(refused)

            world.list().cases.map { it.case.id } shouldBe listOf(readable.id)
        }

        "a hit on a case whose READ is refused is not shown, the root is not shown either when refused" {
            val root = case(title = "root", summary = "the topic")
            val subCase = case(title = "sub", parent = root.id)
            val refusedRoot = case(title = "refused root")
            val world = World(permissions(refused = setOf(subCase.id, refusedRoot.id)))
            listOf(root, subCase, refusedRoot).forEach(world::add)
            world.say(root, t0.plusSeconds(10), "the secret is open sesame")
            world.say(subCase, t0.plusSeconds(20), "the secret is also in the sub-case")
            world.say(refusedRoot, t0.plusSeconds(30), "the secret of the refused case")

            val result = world.search("secret")

            result.cases.map { it.root.case.id } shouldBe listOf(root.id)
            result.cases.single().hits.map { it.caseId } shouldBe listOf(root.id)
        }

        "what the guard refuses is taken out of the counts too, so that no count reveals a case that is not shown" {
            val readable = case(title = "readable")
            val refused = case(title = "refused")
            val subRefused = case(title = "sub", parent = readable.id)
            val world = World(permissions(refused = setOf(refused.id, subRefused.id)))
            listOf(readable, refused, subRefused).forEach(world::add)
            world.say(readable, t0.plusSeconds(10), "the secret is here")
            world.say(subRefused, t0.plusSeconds(20), "the secret is also here")
            world.say(refused, t0.plusSeconds(30), "the secret of the refused case")

            val listing = world.list()
            val search = world.search("secret")

            listing.cases.map { it.case.id } shouldBe listOf(readable.id)
            listing.totalMatched shouldBe 1
            search.cases.map { it.root.case.id } shouldBe listOf(readable.id)
            search.totalCasesMatched shouldBe 1
            search.cases.single().totalHits shouldBe 1
            search.cases.single().hits.map { it.caseId } shouldBe listOf(readable.id)
        }

        "nothing is searched when the user has no case" {
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            every { caseRepository.findAccessibleByUserInNamespace(userId, namespaceId) } returns emptyList()
            val service = CaseHistoryService(caseRepository, caseEventService, permissions())

            val result = service.searchCases(userId, namespaceId, null, everything, "anything", 10)

            result.cases.shouldBeEmpty()
            result.totalCasesMatched shouldBe 0
            verify(exactly = 0) { caseEventService.searchMessages(any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // Roots, activity, current case
        // -------------------------------------------------------------------------

        "a sub-case folds into its root, whose activity is the most recent of the tree" {
            val w = World()
            val root = w.add(case(title = "root", created = t0))
            val child = w.add(case(title = "child", created = t0, parent = root.id))
            w.say(root, t0.plusSeconds(10), "in the root")
            w.say(child, t0.plusSeconds(50), "in the child")

            val listing = w.list()

            listing.totalMatched shouldBe 1
            listing.cases.single().case.id shouldBe root.id
            listing.cases.single().lastMessageAt shouldBe t0.plusSeconds(50)
        }

        "a case without message has its creation as activity" {
            val w = World()
            val quiet = w.add(case(created = t0.plusSeconds(5)))

            w.list().cases.single().lastMessageAt shouldBe quiet.metadata.created
        }

        "a case whose parent is not in the list is its own root" {
            val w = World()
            val orphan = w.add(case(title = "orphan", parent = UUID.randomUUID()))

            w.list().cases.map { it.case.id } shouldBe listOf(orphan.id)
        }

        "cases are listed by most recent activity first" {
            val w = World()
            val old = w.add(case(title = "old"))
            val recent = w.add(case(title = "recent"))
            w.say(old, t0.plusSeconds(1), "x")
            w.say(recent, t0.plusSeconds(100), "y")

            w.list().cases.map { it.case.id } shouldContainExactly listOf(recent.id, old.id)
        }

        "the tree of the current case is left out, from the list and from the search" {
            val w = World()
            val current = w.add(case(title = "current"))
            val currentChild = w.add(case(title = "current child", parent = current.id))
            val other = w.add(case(title = "other"))
            w.say(current, t0.plusSeconds(1), "kubernetes in the current case")
            w.say(currentChild, t0.plusSeconds(2), "kubernetes in its child")
            w.say(other, t0.plusSeconds(3), "kubernetes elsewhere")

            w.list(current = currentChild.id).cases.map { it.case.id } shouldBe listOf(other.id)
            w.search("kubernetes", current = currentChild.id).cases.map { it.root.case.id } shouldBe listOf(other.id)
        }

        "nothing is left out when the current case is not in the list" {
            val w = World()
            val other = w.add(case())

            w.list(current = UUID.randomUUID()).cases.map { it.case.id } shouldBe listOf(other.id)
        }

        // -------------------------------------------------------------------------
        // Period and text filter
        // -------------------------------------------------------------------------

        "the bounds of the period are inclusive" {
            val w = World()
            val before = w.add(case(title = "before"))
            val atFrom = w.add(case(title = "at from"))
            val inside = w.add(case(title = "inside"))
            val atTo = w.add(case(title = "at to"))
            val after = w.add(case(title = "after"))
            val from = t0.plusSeconds(100)
            val to = t0.plusSeconds(300)
            w.say(before, from.minusSeconds(1), "x")
            w.say(atFrom, from, "x")
            w.say(inside, t0.plusSeconds(200), "x")
            w.say(atTo, to, "x")
            w.say(after, to.plusSeconds(1), "x")

            val ids = w.list(period = CasePeriod(from, to)).cases.map { it.case.id }

            ids.toSet() shouldBe setOf(atFrom.id, inside.id, atTo.id)
        }

        "the text filter matches the title or the summary, ignoring case" {
            val w = World()
            val byTitle = w.add(case(title = "Deploy on KUBERNETES"))
            val bySummary = w.add(case(title = "Other", summary = "We compared kubernetes and nomad"))
            w.add(case(title = "Unrelated", summary = "nothing"))

            val ids = w.list(text = "Kubernetes").cases.map { it.case.id }

            ids.toSet() shouldBe setOf(byTitle.id, bySummary.id)
        }

        "the limit cuts the cases shown, and the total counts all the matches" {
            val w = World()
            repeat(5) { w.add(case(title = "case $it")) }

            val listing = w.list(limit = 2)

            listing.cases shouldHaveSize 2
            listing.totalMatched shouldBe 5
        }

        // -------------------------------------------------------------------------
        // Search
        // -------------------------------------------------------------------------

        "a case whose topic is only in its messages is found, with an excerpt, the speaker and the event id" {
            val w = World()
            val c = w.add(case(title = "Untitled"))
            val hit = w.say(c, t0.plusSeconds(5), "We should migrate to Kubernetes next quarter")
            w.add(case(title = "Elsewhere")).also { w.say(it, t0.plusSeconds(6), "nothing about it") }

            val result = w.search("kubernetes")

            result.totalCasesMatched shouldBe 1
            val found = result.cases.single()
            found.root.case.id shouldBe c.id
            found.matchedOn shouldBe setOf(MatchField.MESSAGE)
            found.hits.single().eventId shouldBe hit.id
            found.hits.single().speaker shouldBe "Alice (USER)"
            found.hits.single().excerpt shouldBe "We should migrate to Kubernetes next quarter"
        }

        "a hit in a sub-case is reported under its root, with the id of the sub-case" {
            val w = World()
            val root = w.add(case(title = "root"))
            val child = w.add(case(title = "child", parent = root.id))
            w.say(child, t0.plusSeconds(5), "the secret word is zebra")

            val found = w.search("zebra").cases.single()

            found.root.case.id shouldBe root.id
            found.hits.single().caseId shouldBe child.id
        }

        "the stored form matches are dropped: only the text of the message counts" {
            val c = case(title = "json")
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            every { caseRepository.findAccessibleByUserInNamespace(userId, namespaceId) } returns listOf(c)
            every { caseEventService.findLastMessageTimestamps(any()) } returns emptyMap()
            // The query matches the serialised JSON, where `type` and `content` are keys: the text has neither.
            every { caseEventService.searchMessages(any(), "type", any()) } returns listOf(message(c.id, t0, "hello there"))
            val service = CaseHistoryService(caseRepository, caseEventService, permissions())

            val result = service.searchCases(userId, namespaceId, null, everything, "type", 10)

            result.cases.shouldBeEmpty()
            result.totalCasesMatched shouldBe 0
        }

        "a title or a summary that matches gives a case with no hit" {
            val w = World()
            val byTitle = w.add(case(title = "Kubernetes migration"))
            val bySummary = w.add(case(title = "Other", summary = "About KUBERNETES costs"))

            val result = w.search("kubernetes")

            result.totalCasesMatched shouldBe 2
            val found = result.cases.associateBy { it.root.case.id }
            found.getValue(byTitle.id).matchedOn shouldBe setOf(MatchField.TITLE)
            found.getValue(byTitle.id).hits.shouldBeEmpty()
            found.getValue(bySummary.id).matchedOn shouldBe setOf(MatchField.SUMMARY)
        }

        "the cases are ordered by their most recent hit" {
            val w = World()
            val first = w.add(case(title = "first"))
            val second = w.add(case(title = "second"))
            w.say(first, t0.plusSeconds(10), "alpha beta")
            w.say(second, t0.plusSeconds(500), "alpha gamma")
            w.say(first, t0.plusSeconds(20), "alpha again")

            w.search("alpha").cases.map { it.root.case.id } shouldContainExactly listOf(second.id, first.id)
        }

        "a case shows at most 3 hits, newest first, and counts them all" {
            val w = World()
            val c = w.add(case())
            (1..5).forEach { w.say(c, t0.plusSeconds(it.toLong()), "needle number $it") }

            val found = w.search("needle").cases.single()

            found.hits shouldHaveSize 3
            found.totalHits shouldBe 5
            found.hits.map { it.timestamp } shouldContainExactly listOf(5L, 4L, 3L).map { t0.plusSeconds(it) }
        }

        "a search shows at most 10 cases, 3 hits each, 30 in all, and counts the matches before the cap" {
            val w = World()
            repeat(12) { index ->
                val c = w.add(case(title = "case $index"))
                (1..5).forEach { w.say(c, t0.plusSeconds(index * 100L + it), "needle $it") }
            }

            val result = w.search("needle", limit = 50)

            result.cases shouldHaveSize 10
            result.totalCasesMatched shouldBe 12
            result.cases.forEach { it.hits.size shouldBeLessThanOrEqual 3 }
            result.cases.sumOf { it.hits.size } shouldBeLessThanOrEqual 30
            result.cases.all { it.totalHits == 5 } shouldBe true
        }

        "the limit of the search is the number of cases shown" {
            val w = World()
            repeat(4) { index -> w.say(w.add(case()), t0.plusSeconds(index.toLong()), "needle") }

            val result = w.search("needle", limit = 2)

            result.cases shouldHaveSize 2
            result.totalCasesMatched shouldBe 4
        }

        "rowsCapped is set when the repository returns the 300 rows it is limited to" {
            val c = case()
            val caseRepository = mockk<CaseRepository>()
            val caseEventService = mockk<CaseEventService>()
            every { caseRepository.findAccessibleByUserInNamespace(userId, namespaceId) } returns listOf(c)
            every { caseEventService.findLastMessageTimestamps(any()) } returns emptyMap()
            val service = CaseHistoryService(caseRepository, caseEventService, permissions())

            fun rows(count: Int) = (1..count).map { message(c.id, t0.plusSeconds(it.toLong()), "needle $it") }

            every { caseEventService.searchMessages(any(), any(), CaseHistoryService.MAX_ROWS) } returns rows(300)
            service.searchCases(userId, namespaceId, null, everything, "needle", 10).rowsCapped shouldBe true

            every { caseEventService.searchMessages(any(), any(), CaseHistoryService.MAX_ROWS) } returns rows(299)
            service.searchCases(userId, namespaceId, null, everything, "needle", 10).rowsCapped shouldBe false
        }

        // -------------------------------------------------------------------------
        // Excerpts
        // -------------------------------------------------------------------------

        "a short text is its own excerpt" {
            CaseHistoryService.excerpt("a short needle here", "needle") shouldBe "a short needle here"
        }

        "a long text is cut around the first match, with an ellipsis at each cut end" {
            val text = "a".repeat(1000) + "NEEDLE" + "b".repeat(1000)

            val excerpt = CaseHistoryService.excerpt(text, "needle")

            excerpt shouldStartWith "…"
            excerpt shouldEndWith "…"
            excerpt shouldContain "NEEDLE"
            excerpt.length shouldBe CaseHistoryService.EXCERPT_CHARS + 2
        }

        "an excerpt of a match at the start has no leading ellipsis, and one at the end no trailing one" {
            val atStart = CaseHistoryService.excerpt("needle" + "b".repeat(1000), "needle")
            val atEnd = CaseHistoryService.excerpt("a".repeat(1000) + "needle", "needle")

            atStart shouldStartWith "needle"
            atStart shouldEndWith "…"
            atEnd shouldStartWith "…"
            atEnd shouldEndWith "needle"
        }

        "an excerpt never splits an emoji" {
            val text = "\uD83D\uDE00".repeat(500) + "needle" + "\uD83D\uDE00".repeat(500)

            val excerpt = CaseHistoryService.excerpt(text, "needle")

            excerpt shouldContain "needle"
            excerpt.codePoints().toArray().none { it in 0xD800..0xDFFF } shouldBe true
        }
    })
