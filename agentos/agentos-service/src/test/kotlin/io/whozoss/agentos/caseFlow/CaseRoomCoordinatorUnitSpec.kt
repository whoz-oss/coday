package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseEvent.CaseHandRaiseRegistry
import io.whozoss.agentos.caseEvent.HandRaise
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import java.time.Instant
import java.util.UUID

/**
 * What [CaseRoomCoordinator] does for the room of a case: who wakes the observer, which hands it lowers or keeps, and
 * which agent it excludes when a turn settles. The observer is a relaxed mock, the registry is the real one.
 */
class CaseRoomCoordinatorUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val member = Actor(userId.toString(), "Member", ActorRole.USER)
        val raisedAt = Instant.parse("2026-01-01T10:00:00Z")

        class Fixture(
            guest: Boolean = false,
            withGuestPolicy: Boolean = true,
        ) {
            val observer: CaseRoomObserverService = mockk(relaxed = true)
            val registry = CaseHandRaiseRegistry()
            val guestPolicy: CaseGuestPolicy = mockk { every { isGuest(any(), any()) } returns guest }
            val coordinator =
                CaseRoomCoordinator(observer, registry, guestPolicy.takeIf { withGuestPolicy })

            fun case(invited: List<String> = listOf("qa")) = Case(namespaceId = namespaceId, invitedAgentNames = invited)

            fun raise(
                caseId: UUID,
                vararg agentNames: String,
            ) = registry.replaceAll(caseId, agentNames.map { HandRaise(it, "Point of $it", raisedAt) })
        }

        fun userMessage(
            caseId: UUID,
            startsAgentTurn: Boolean = true,
        ): CaseEvent =
            MessageEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                actor = member,
                content = listOf(MessageContent.Text("hello")),
                startsAgentTurn = startsAgentTurn,
            )

        fun finished(
            caseId: UUID,
            agentName: String,
        ): CaseEvent = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = agentName)

        // -------------------------------------------------------------------------
        // onHumanMessage
        // -------------------------------------------------------------------------

        "a team message of a member wakes the observer of a case that has invited agents" {
            val f = Fixture()
            val case = f.case()

            f.coordinator.onHumanMessage(case, member)

            verify(exactly = 1) { f.observer.onHumanMessage(case.id) }
        }

        "a team message of a guest does not wake the observer" {
            val f = Fixture(guest = true)
            val case = f.case()

            f.coordinator.onHumanMessage(case, member)

            verify(exactly = 0) { f.observer.onHumanMessage(any()) }
        }

        "a team message in a case without invited agents does not wake the observer" {
            val f = Fixture()

            f.coordinator.onHumanMessage(f.case(invited = emptyList()), member)

            verify(exactly = 0) { f.observer.onHumanMessage(any()) }
        }

        "a team message of an unknown case does not wake the observer" {
            val f = Fixture()

            f.coordinator.onHumanMessage(null, member)

            verify(exactly = 0) { f.observer.onHumanMessage(any()) }
        }

        "a team message of an actor whose id is not a UUID does not wake the observer and asks nobody" {
            val f = Fixture()

            f.coordinator.onHumanMessage(f.case(), Actor("not-a-uuid", "System", ActorRole.USER))

            verify(exactly = 0) { f.observer.onHumanMessage(any()) }
            verify(exactly = 0) { f.guestPolicy.isGuest(any(), any()) }
        }

        "without a guest policy nobody is taken for a guest" {
            val f = Fixture(withGuestPolicy = false)
            val case = f.case()

            f.coordinator.onHumanMessage(case, member)

            verify(exactly = 1) { f.observer.onHumanMessage(case.id) }
        }

        // -------------------------------------------------------------------------
        // Hands
        // -------------------------------------------------------------------------

        "a turn that starts stops the observer and lowers the hand of the agent it names, without remembering it" {
            val f = Fixture()
            val caseId = UUID.randomUUID()
            f.raise(caseId, "qa", "architect")

            f.coordinator.onTurnStarting(caseId, "QA")

            verify(exactly = 1) { f.observer.cancel(caseId) }
            f.registry.list(caseId).map { it.agentName } shouldBe listOf("architect")
            f.registry.dismissedOf(caseId) shouldBe emptyList()
        }

        "a turn that starts without naming an agent only stops the observer" {
            val f = Fixture()
            val caseId = UUID.randomUUID()
            f.raise(caseId, "qa")

            f.coordinator.onTurnStarting(caseId, null)

            verify(exactly = 1) { f.observer.cancel(caseId) }
            f.registry.list(caseId).map { it.agentName } shouldBe listOf("qa")
        }

        "giving the floor lowers the hand without remembering it and without touching the observer" {
            val f = Fixture()
            val caseId = UUID.randomUUID()
            f.raise(caseId, "qa")

            f.coordinator.onFloorGiven(caseId, "qa")

            f.registry.list(caseId) shouldBe emptyList()
            f.registry.dismissedOf(caseId) shouldBe emptyList()
            verify(exactly = 0) { f.observer.cancel(any()) }
        }

        "cancelling the observer leaves the hands as they are" {
            val f = Fixture()
            val caseId = UUID.randomUUID()
            f.raise(caseId, "qa")

            f.coordinator.cancelObserver(caseId)

            verify(exactly = 1) { f.observer.cancel(caseId) }
            f.registry.list(caseId).map { it.agentName } shouldBe listOf("qa")
        }

        "a deleted message lowers the hands and stops the observer but keeps the dismissed hands" {
            val f = Fixture()
            val caseId = UUID.randomUUID()
            f.raise(caseId, "qa", "architect")
            f.registry.dismiss(caseId, "architect")

            f.coordinator.onMessageDeleted(caseId)

            verify(exactly = 1) { f.observer.cancel(caseId) }
            f.registry.list(caseId) shouldBe emptyList()
            f.registry.dismissedOf(caseId).map { it.agentName } shouldBe listOf("architect")
        }

        "forgetting a case drops its hands, its dismissed hands and the pending look of the observer" {
            val f = Fixture()
            val caseId = UUID.randomUUID()
            f.raise(caseId, "qa", "architect")
            f.registry.dismiss(caseId, "architect")

            f.coordinator.forget(caseId)

            verify(exactly = 1) { f.observer.cancel(caseId) }
            f.registry.list(caseId) shouldBe emptyList()
            f.registry.dismissedOf(caseId) shouldBe emptyList()
        }

        // -------------------------------------------------------------------------
        // onTurnSettled
        // -------------------------------------------------------------------------

        "a settled turn tells the observer about the last agent that spoke in the last turn" {
            val f = Fixture()
            val case = f.case(invited = listOf("qa", "architect"))
            val events =
                listOf(
                    userMessage(case.id),
                    finished(case.id, "architect"),
                    userMessage(case.id),
                    finished(case.id, "qa"),
                )

            f.coordinator.onTurnSettled(case, events, mockk(relaxed = true))

            verify(exactly = 1) { f.observer.onAgentTurnFinished(case.id, "qa") }
            verify(exactly = 1) { f.observer.onAgentTurnFinished(any(), any()) }
        }

        "a settled turn does not tell the observer about an agent that spoke before the last turn started" {
            val f = Fixture()
            val case = f.case()
            val events = listOf(userMessage(case.id), finished(case.id, "qa"), userMessage(case.id))

            f.coordinator.onTurnSettled(case, events, mockk(relaxed = true))

            verify(exactly = 0) { f.observer.onAgentTurnFinished(any(), any()) }
        }

        "a team message that does not start a turn does not end the turn before it" {
            val f = Fixture()
            val case = f.case()
            val events =
                listOf(
                    userMessage(case.id),
                    finished(case.id, "qa"),
                    userMessage(case.id, startsAgentTurn = false),
                )

            f.coordinator.onTurnSettled(case, events, mockk(relaxed = true))

            verify(exactly = 1) { f.observer.onAgentTurnFinished(case.id, "qa") }
        }

        "a settled turn in a case without invited agents tells nobody" {
            val f = Fixture()
            val case = f.case(invited = emptyList())
            val events = listOf(userMessage(case.id), finished(case.id, "qa"))

            f.coordinator.onTurnSettled(case, events, mockk(relaxed = true))

            verify(exactly = 0) { f.observer.onAgentTurnFinished(any(), any()) }
        }

        // -------------------------------------------------------------------------
        // No room at all
        // -------------------------------------------------------------------------

        "a coordinator without observer, registry or guest policy does nothing and throws nothing" {
            val coordinator = CaseRoomCoordinator(null, null, null)
            val case = Case(namespaceId = namespaceId, invitedAgentNames = listOf("qa"))

            coordinator.onHumanMessage(case, member)
            coordinator.onTurnStarting(case.id, "qa")
            coordinator.onFloorGiven(case.id, "qa")
            coordinator.cancelObserver(case.id)
            coordinator.onMessageDeleted(case.id)
            coordinator.forget(case.id)
            coordinator.onTurnSettled(case, listOf(userMessage(case.id), finished(case.id, "qa")), mockk(relaxed = true))
        }
    })
