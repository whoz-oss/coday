package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

/** Unit tests for [CaseEventServiceImpl.findByParentAfter], the `after` cursor of the case-event fetch. */
class CaseEventServiceImplUnitSpec :
    StringSpec({
        timeout = 5000

        val namespaceId = UUID.randomUUID()
        val base = Instant.parse("2026-01-01T00:00:00Z")

        fun event(
            caseId: UUID,
            secondsAfterBase: Long,
        ): CaseEvent =
            WarnEvent(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                namespaceId = namespaceId,
                caseId = caseId,
                timestamp = base.plusSeconds(secondsAfterBase),
                message = "event $secondsAfterBase",
            )

        /** A service holding three events (0, 1, 2) of a case and one event of another case. */
        class Fixture {
            val service = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseId: UUID = UUID.randomUUID()
            val otherCaseId: UUID = UUID.randomUUID()
            val events = listOf(0L, 1L, 2L).map { service.create(event(caseId, it)) }
            val otherCaseEvent = service.create(event(otherCaseId, 1))
        }

        "without a cursor, returns every event in the order of findByParent" {
            val f = Fixture()

            f.service.findByParentAfter(f.caseId, null) shouldBe f.service.findByParent(f.caseId)
            f.service.findByParentAfter(f.caseId, null).map { it.id } shouldBe f.events.map { it.id }
        }

        "with a cursor in the middle, returns only the events strictly after it, in order" {
            val f = Fixture()

            f.service.findByParentAfter(f.caseId, f.events[0].id).map { it.id } shouldBe listOf(f.events[1].id, f.events[2].id)
            f.service.findByParentAfter(f.caseId, f.events[1].id).map { it.id } shouldBe listOf(f.events[2].id)
        }

        "with the cursor on the last event, returns an empty list" {
            val f = Fixture()

            f.service.findByParentAfter(f.caseId, f.events.last().id) shouldBe emptyList<CaseEvent>()
        }

        "with an unknown cursor, returns the full list" {
            val f = Fixture()

            f.service.findByParentAfter(f.caseId, UUID.randomUUID()).map { it.id } shouldBe f.events.map { it.id }
        }

        "with the id of an event of another case, returns the full list" {
            val f = Fixture()

            f.service.findByParentAfter(f.caseId, f.otherCaseEvent.id).map { it.id } shouldBe f.events.map { it.id }
        }

        "on a case without events, returns an empty list whatever the cursor" {
            val f = Fixture()
            val emptyCaseId = UUID.randomUUID()

            f.service.findByParentAfter(emptyCaseId, null) shouldBe emptyList<CaseEvent>()
            f.service.findByParentAfter(emptyCaseId, f.events[0].id) shouldBe emptyList<CaseEvent>()
        }
    })
