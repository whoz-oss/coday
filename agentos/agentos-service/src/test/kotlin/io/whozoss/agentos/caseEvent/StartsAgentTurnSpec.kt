package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import java.util.UUID

class StartsAgentTurnSpec : StringSpec({
    val namespaceId: UUID = UUID.randomUUID()
    val caseId: UUID = UUID.randomUUID()

    fun message(role: ActorRole) =
        MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor(id = "a", displayName = "A", role = role),
            content = listOf(MessageContent.Text("hello")),
        )

    "an agent selection starts a turn" {
        val selection = AgentSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "loop")

        selection.startsAgentTurn() shouldBe true
    }

    "a user message starts a turn, an agent message does not" {
        message(ActorRole.USER).startsAgentTurn() shouldBe true
        message(ActorRole.AGENT).startsAgentTurn() shouldBe false
    }

    "other events do not start a turn" {
        val warning: CaseEvent = WarnEvent(namespaceId = namespaceId, caseId = caseId, message = "x")

        warning.startsAgentTurn() shouldBe false
    }
})
