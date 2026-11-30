package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import java.util.UUID

class ContextResetSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agentId = UUID.randomUUID()
        val user = Actor(id = "user-1", displayName = "Ada", role = ActorRole.USER)
        val agent = Actor(id = agentId.toString(), displayName = "Agent", role = ActorRole.AGENT)

        fun userMessage(
            text: String,
            startsAgentTurn: Boolean = true,
            rerunOf: UUID? = null,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = user,
            content = listOf(MessageContent.Text(text)),
            startsAgentTurn = startsAgentTurn,
            rerunOf = rerunOf,
        )

        fun agentMessage(text: String) =
            MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = agent, content = listOf(MessageContent.Text(text)))

        fun selected() = AgentSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "agent")

        fun finished() = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "agent")

        fun toolRequest(id: String = "t") =
            ToolRequestEvent(namespaceId = namespaceId, caseId = caseId, toolRequestId = id, toolName = "CASE__X", args = null)

        fun toolResponse(
            id: String = "t",
            metadata: Map<String, Any?> = emptyMap(),
            success: Boolean = true,
        ) = ToolResponseEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            toolRequestId = id,
            toolName = "CASE__X",
            output = MessageContent.Text("ok"),
            success = success,
            toolMetadata = metadata,
        )

        fun reset(
            kind: ContextResetKind,
            id: String = "reset",
        ) = toolResponse(id, mapOf(CONTEXT_RESET_METADATA_KEY to kind.name))

        /** An ordinary turn: the user message and what the agent did for it, tool call included. */
        fun turn(message: MessageEvent): List<CaseEvent> =
            listOf(message, selected(), toolRequest(), toolResponse(), agentMessage("reply"), finished())

        "without any reset the receiver itself is returned" {
            val log = turn(userMessage("one")) + turn(userMessage("two"))

            log.sinceContextReset() shouldBeSameInstanceAs log
        }

        "an empty list stays as it is" {
            val log = emptyList<CaseEvent>()

            log.sinceContextReset() shouldBeSameInstanceAs log
        }

        "a CLEAR cuts at the user message of the turn of the reset and keeps everything after" {
            val first = turn(userMessage("one"))
            val second = turn(userMessage("two"))
            val three = userMessage("three")
            val request = toolRequest("reset")
            val response = reset(ContextResetKind.CLEAR)
            val answer = agentMessage("done")
            val four = userMessage("four")
            val selection = selected()
            val log = first + second + listOf(three, selection, request, response, answer, four)

            log.sinceContextReset() shouldBe listOf(three, selection, request, response, answer, four)
        }

        "a COMPACT cuts the same way" {
            val first = turn(userMessage("one"))
            val two = userMessage("two")
            val request = toolRequest("reset")
            val response = reset(ContextResetKind.COMPACT)
            val log = first + listOf(two, request, response)

            log.sinceContextReset() shouldBe listOf(two, request, response)
        }

        "the last reset wins" {
            val two = userMessage("two")
            val three = userMessage("three")
            val firstReset = reset(ContextResetKind.CLEAR, "r1")
            val secondReset = reset(ContextResetKind.COMPACT, "r2")
            val log =
                listOf(userMessage("one"), two, toolRequest("r1"), firstReset, agentMessage("a")) +
                    listOf(three, toolRequest("r2"), secondReset)

            log.sinceContextReset().first() shouldBe three
            log.sinceContextReset().size shouldBe 3
        }

        "a failed tool response carrying the key is not a reset" {
            val log =
                listOf(
                    userMessage("one"),
                    agentMessage("a"),
                    userMessage("two"),
                    toolRequest("r"),
                    toolResponse("r", mapOf(CONTEXT_RESET_METADATA_KEY to ContextResetKind.CLEAR.name), success = false),
                )

            log.sinceContextReset() shouldBeSameInstanceAs log
        }

        "an unknown value of the key is not a reset" {
            val log =
                listOf(
                    userMessage("one"),
                    agentMessage("a"),
                    userMessage("two"),
                    toolRequest("r"),
                    toolResponse("r", mapOf(CONTEXT_RESET_METADATA_KEY to "ERASE")),
                    toolResponse("s", mapOf(CONTEXT_RESET_METADATA_KEY to null)),
                )

            log.sinceContextReset() shouldBeSameInstanceAs log
        }

        "a passive user message and an agent message are not turn starts" {
            val two = userMessage("two")
            val request = toolRequest("reset")
            val response = reset(ContextResetKind.CLEAR)
            val log =
                listOf(userMessage("one"), agentMessage("a"), two, userMessage("just chatting", startsAgentTurn = false)) +
                    listOf(agentMessage("b"), request, response)

            log.sinceContextReset() shouldBe listOf(two) + log.drop(3)
        }

        "a run resumed by an answer cuts at the user message before the question" {
            val one = userMessage("one")
            val question = QuestionEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "agent", question = "?")
            val answer = question.createAnswer(user, "yes")
            val request = toolRequest("reset")
            val response = reset(ContextResetKind.COMPACT)
            val log = listOf(userMessage("zero"), agentMessage("a"), one, question, answer, request, response)

            log.sinceContextReset() shouldBe listOf(one, question, answer, request, response)
        }

        "a reset with no turn-starting user message before it cuts nothing" {
            val log = listOf(agentMessage("a"), userMessage("chat", startsAgentTurn = false), toolRequest("r"), reset(ContextResetKind.CLEAR))

            log.sinceContextReset() shouldBeSameInstanceAs log
        }

        "a user message after the reset does not move the cut" {
            val two = userMessage("two")
            val log = listOf(userMessage("one"), two, toolRequest("reset"), reset(ContextResetKind.CLEAR), userMessage("three"))

            log.sinceContextReset().first() shouldBe two
            log.sinceContextReset().size shouldBe 4
        }

        "the log itself is untouched" {
            val log = turn(userMessage("one")) + listOf(userMessage("two"), toolRequest("reset"), reset(ContextResetKind.CLEAR))
            val before = log.toList()

            log.sinceContextReset()

            log shouldBe before
        }

        "composed with effectiveConversation: a re-run of a message before the reset removes it, so nothing is cut" {
            val one = userMessage("one")
            val two = userMessage("two")
            val rerun = userMessage("one, edited", rerunOf = one.id)
            val log = listOf(one, agentMessage("a"), two, toolRequest("reset"), reset(ContextResetKind.CLEAR), rerun)

            val effective = log.effectiveConversation()

            effective shouldBe listOf(rerun)
            effective.sinceContextReset() shouldBeSameInstanceAs effective
        }
    })
