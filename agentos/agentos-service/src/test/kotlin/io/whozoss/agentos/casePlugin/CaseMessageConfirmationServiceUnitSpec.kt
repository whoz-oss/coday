package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * Unit tests for [CaseMessageConfirmationService]: what counts as the confirmation of a message, and what does not.
 * The history is a real (in-memory) one, written the way the run writes it when the tool suspends it.
 */
class CaseMessageConfirmationServiceUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val runCaseId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val targetId: UUID = UUID.randomUUID()
        val t0: Instant = Instant.parse("2026-03-01T10:00:00Z")
        val mapper = jacksonObjectMapper()
        val text = "The Nimbus call moved to Thursday at 10:00."

        class TestClock(
            var now: Instant,
        ) : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = this

            override fun instant(): Instant = now
        }

        class World {
            val clock = TestClock(t0)
            val events: CaseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = CaseMessageConfirmationService(events, clock)
            private var tick = 0L

            private fun at() = t0.plusSeconds(++tick)

            fun proposal(
                target: UUID = targetId,
                agent: String? = null,
                body: String = text,
                case: UUID = runCaseId,
                user: UUID = userId,
            ) = service.proposal(case, user, target, agent, body)

            /** What the run records when the tool suspends it: the response that freezes the proposal, then the question. */
            fun asked(
                proposal: CaseMessageProposal,
                toolName: String = "CASE__SendCaseMessage",
                questionTo: UUID? = userId,
            ) {
                events.create(
                    ToolResponseEvent(
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        timestamp = at(),
                        toolRequestId = "r-${proposal.questionId}",
                        toolName = toolName,
                        output = MessageContent.Text("Awaiting user answer"),
                        success = false,
                        structuredOutput = mapper.valueToTree(proposal),
                    ),
                )
                events.create(
                    QuestionEvent(
                        metadata = EntityMetadata(id = proposal.questionId),
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        timestamp = at(),
                        agentId = UUID.randomUUID(),
                        agentName = "Historian",
                        question = "Send?",
                        options = listOf(CaseMessageOptions.CONFIRM, CaseMessageOptions.CANCEL),
                        questionType = QuestionType.SINGLE_CHOICE,
                        userId = questionTo,
                    ),
                )
            }

            fun answered(
                proposal: CaseMessageProposal,
                answer: String = CaseMessageOptions.CONFIRM,
                by: UUID = userId,
            ) {
                events.create(
                    AnswerEvent(
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        timestamp = at(),
                        questionId = proposal.questionId,
                        actor = Actor(id = by.toString(), displayName = "Alice", role = ActorRole.USER),
                        answer = answer,
                    ),
                )
            }

            fun userTurn() {
                events.create(
                    MessageEvent(
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        timestamp = at(),
                        actor = Actor(id = userId.toString(), displayName = "Alice", role = ActorRole.USER),
                        content = listOf(MessageContent.Text("another request")),
                        startsAgentTurn = true,
                    ),
                )
            }

            fun sent(toolName: String = "CASE__SendCaseMessage") {
                events.create(
                    ToolResponseEvent(
                        namespaceId = namespaceId,
                        caseId = runCaseId,
                        timestamp = at(),
                        toolRequestId = "sent",
                        toolName = toolName,
                        output = MessageContent.Text("The note was left"),
                        success = true,
                    ),
                )
            }

            fun status(
                target: UUID = targetId,
                agent: String? = null,
                body: String = text,
            ) = service.confirmation(runCaseId, userId, target, agent, body).status
        }

        val none = CaseMessageConfirmation.Status.NONE
        val confirmed = CaseMessageConfirmation.Status.CONFIRMED
        val declined = CaseMessageConfirmation.Status.DECLINED

        "nothing has been asked yet" {
            World().status() shouldBe none
        }

        "a proposal that was not answered is not a confirmation" {
            val w = World()
            w.asked(w.proposal())

            w.status() shouldBe none
        }

        "the answer Send confirms exactly the message that was asked" {
            val w = World()
            val p = w.proposal()
            w.asked(p)
            w.answered(p)

            w.status() shouldBe confirmed
        }

        "any other answer declines it" {
            val w = World()
            val p = w.proposal()
            w.asked(p)
            w.answered(p, answer = CaseMessageOptions.CANCEL)

            w.status() shouldBe declined
        }

        "another text, target or agent is not covered by the confirmation" {
            val w = World()
            val p = w.proposal()
            w.asked(p)
            w.answered(p)

            w.status(body = "$text And bring the contract.") shouldBe none
            w.status(target = UUID.randomUUID()) shouldBe none
            w.status(agent = "Historian") shouldBe none
        }

        "the answer of someone else, or a question addressed to someone else, does not count" {
            val other = UUID.randomUUID()
            val someoneElsesAnswer = World()
            val p1 = someoneElsesAnswer.proposal()
            someoneElsesAnswer.asked(p1)
            someoneElsesAnswer.answered(p1, by = other)
            someoneElsesAnswer.status() shouldBe none

            val notForTheUser = World()
            val p2 = notForTheUser.proposal()
            notForTheUser.asked(p2, questionTo = other)
            notForTheUser.answered(p2)
            notForTheUser.status() shouldBe none
        }

        "a response of another tool, or a proposal asked in another case, is not a proposal" {
            val otherTool = World()
            val p1 = otherTool.proposal()
            otherTool.asked(p1, toolName = "CASE__ShareCase")
            otherTool.answered(p1)
            otherTool.status() shouldBe none

            val otherCase = World()
            val p2 = otherCase.proposal(case = UUID.randomUUID())
            otherCase.asked(p2)
            otherCase.answered(p2)
            otherCase.status() shouldBe none
        }

        "a confirmation is used once: a message sent after the answer closes it" {
            val w = World()
            val p = w.proposal()
            w.asked(p)
            w.answered(p)
            w.sent()

            w.status() shouldBe none
        }

        "a response of another tool does not close it" {
            val w = World()
            val p = w.proposal()
            w.asked(p)
            w.answered(p)
            w.sent(toolName = "CASE__ReadCase")

            w.status() shouldBe confirmed
        }

        "a new request of the user ends the confirmation" {
            val w = World()
            val p = w.proposal()
            w.asked(p)
            w.answered(p)
            w.userTurn()

            w.status() shouldBe none
        }

        "the confirmation ends after the time to live" {
            val w = World()
            val p = w.proposal()
            w.asked(p)
            w.answered(p)

            w.clock.now = t0.plus(CaseMessageConfirmationService.CONFIRMATION_TTL).minusSeconds(1)
            w.status() shouldBe confirmed
            w.clock.now = t0.plus(CaseMessageConfirmationService.CONFIRMATION_TTL).plus(Duration.ofSeconds(1))
            w.status() shouldBe none
        }

        "the question shows the exact text, the case and what will happen" {
            val w = World()
            val target = Case(metadata = EntityMetadata(id = targetId), namespaceId = namespaceId, title = "Vendor talks")

            val note = w.service.question(target, null, text)
            val agent = w.service.question(target, "Historian", text)

            note shouldContain "Vendor talks"
            note shouldContain "agentos://case/$targetId"
            note shouldContain text
            note shouldContain "no agent will start"
            agent shouldContain "The agent Historian of that case will work on it"
            note shouldContain "\"${CaseMessageOptions.CONFIRM}\""
            note shouldContain "\"${CaseMessageOptions.CANCEL}\""
        }
    })
