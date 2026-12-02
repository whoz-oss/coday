package io.whozoss.agentos.lumisdata

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID

/**
 * [decideOutcome]: what is said to the Slack user once the first turn of a case handed back. Pure, no coroutine.
 *
 * The events are built the way a real turn records them: the user message, the agent selection, the running and
 * finished markers around what the agent said and did.
 */
class LumisdataOutcomeUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agentId = UUID.randomUUID()
        val user = Actor(id = UUID.randomUUID().toString(), displayName = "Jane", role = ActorRole.USER)
        val agent = Actor(id = agentId.toString(), displayName = "Astra", role = ActorRole.AGENT)

        fun userMessage(text: String) = MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = user, content = listOf(MessageContent.Text(text)))

        fun agentMessage(vararg parts: MessageContent) = MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = agent, content = parts.toList())

        fun agentSays(text: String) = agentMessage(MessageContent.Text(text))

        val selected = AgentSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Astra")
        val running = AgentRunningEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Astra")
        val finished = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Astra")

        fun question(
            text: String,
            options: List<String>? = null,
        ) = QuestionEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Astra", question = text, options = options)

        fun pending() =
            PendingConfirmationEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                toolRequestId = "call-1",
                toolName = "FILES__remove",
                inputJson = "{}",
            )

        fun idle(vararg events: CaseEvent): Outcome = decideOutcome(CaseStatus.IDLE, events.toList())

        // -------------------------------------------------------------------------
        // AC2: the answer is the final agent message, and only it
        // -------------------------------------------------------------------------

        "the answer is the final agent message, with none of the steps that led to it" {
            val outcome =
                idle(
                    userMessage("What are my missions?"),
                    selected,
                    running,
                    agentSays("Let me look that up."),
                    ToolRequestEvent(namespaceId = namespaceId, caseId = caseId, toolRequestId = "call-1", toolName = "MISSIONS__list", args = "{}"),
                    ToolResponseEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        toolRequestId = "call-1",
                        toolName = "MISSIONS__list",
                        output = MessageContent.Text("TOOL OUTPUT: 3 missions"),
                    ),
                    TextChunkEvent(namespaceId = namespaceId, caseId = caseId, chunk = "chunk"),
                    WarnEvent(namespaceId = namespaceId, caseId = caseId, message = "a warning"),
                    agentSays("You have **3** missions."),
                    finished,
                )

            outcome shouldBe Outcome.Answer("You have **3** missions.")
        }

        "the text parts of the final message are joined with a line break, and nothing else of it" {
            val outcome =
                idle(
                    userMessage("hi"),
                    selected,
                    agentMessage(
                        MessageContent.Text("First."),
                        MessageContent.Image(content = "base64", mimeType = "image/png"),
                        MessageContent.Text("Second."),
                    ),
                    finished,
                )

            outcome shouldBe Outcome.Answer("First.\nSecond.")
        }

        "only what follows the last user message counts: an earlier answer is never sent again" {
            val outcome =
                idle(
                    userMessage("first"),
                    selected,
                    agentSays("answer to the first"),
                    finished,
                    userMessage("second"),
                    selected,
                    finished,
                )

            outcome shouldBe Outcome.Failed
        }

        "a message of a human who is not the agent is not an answer" {
            val outcome = idle(userMessage("hi"), selected, userMessage("anyone there?"), finished)

            outcome shouldBe Outcome.Failed
        }

        "a turn that ended with no agent message is a failure: the user is never left without a word" {
            idle(userMessage("hi"), selected, running, finished) shouldBe Outcome.Failed
            idle(userMessage("hi")) shouldBe Outcome.Failed
            idle() shouldBe Outcome.Failed
        }

        "an agent message with no text is not an answer" {
            val outcome =
                idle(
                    userMessage("hi"),
                    selected,
                    agentMessage(MessageContent.Image(content = "base64", mimeType = "image/png")),
                    agentSays("   "),
                    finished,
                )

            outcome shouldBe Outcome.Failed
        }

        // -------------------------------------------------------------------------
        // AC7: the agent waits for the user
        // -------------------------------------------------------------------------

        "an unresolved pending confirmation is a question, worded by the agent message that follows it" {
            val outcome =
                idle(
                    userMessage("delete the report"),
                    selected,
                    running,
                    pending(),
                    agentSays("I am about to delete report.md. Do you confirm?"),
                    finished,
                )

            outcome shouldBe Outcome.Question("I am about to delete report.md. Do you confirm?")
        }

        "a pending confirmation with no agent text still asks, with a fixed sentence" {
            val outcome = idle(userMessage("delete the report"), selected, pending(), finished)

            outcome shouldBe Outcome.Question(LumisdataTexts.CONFIRMATION_FALLBACK)
        }

        "a resolved confirmation is not a question" {
            val confirmation = pending()
            val outcome =
                idle(
                    userMessage("delete the report"),
                    selected,
                    confirmation,
                    ConfirmationResolvedEvent(namespaceId = namespaceId, caseId = caseId, pendingEventId = confirmation.id, confirmed = true),
                    agentSays("Done, the report is deleted."),
                    finished,
                )

            outcome shouldBe Outcome.Answer("Done, the report is deleted.")
        }

        "an unanswered question is posted, its options listed" {
            val outcome =
                idle(
                    userMessage("book a room"),
                    selected,
                    running,
                    question("Which room?", options = listOf("Room A", "Room B")),
                    finished,
                )

            outcome shouldBe Outcome.Question("Which room?\n\n- Room A\n- Room B")
        }

        "an unanswered question without options is posted as it is" {
            val outcome = idle(userMessage("book a room"), selected, question("Which room?"), finished)

            outcome shouldBe Outcome.Question("Which room?")
        }

        "blank options are not listed" {
            val outcome = idle(userMessage("book a room"), selected, question("Which room?", options = listOf("", "  ")), finished)

            outcome shouldBe Outcome.Question("Which room?")
        }

        "an answered question is not a question any more" {
            val asked = question("Which room?")
            val outcome =
                idle(
                    userMessage("book a room"),
                    selected,
                    asked,
                    AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = user, answer = "Room A"),
                    agentSays("Room A is booked."),
                    finished,
                )

            outcome shouldBe Outcome.Answer("Room A is booked.")
        }

        "a question the agent went on from, with a message after it, is not pending" {
            val outcome =
                idle(
                    userMessage("book a room"),
                    selected,
                    question("Which room?"),
                    agentSays("No answer needed, I picked Room A."),
                    finished,
                )

            outcome shouldBe Outcome.Answer("No answer needed, I picked Room A.")
        }

        "the invitation to the web follows a question, with the link of the case when there is one" {
            val outcome = Outcome.Question("Which room?")

            LumisdataTexts.render(outcome, link = null) shouldBe
                "Which room?\n\nAstra is waiting for your answer: please continue in Astra on the web."
            LumisdataTexts.render(outcome, link = "https://astra.example.com/agentos/home?ns=n&case=c") shouldBe
                "Which room?\n\nAstra is waiting for your answer: please continue in Astra on the web: " +
                "https://astra.example.com/agentos/home?ns=n&case=c"
        }

        // -------------------------------------------------------------------------
        // AC8: an error is never silenced
        // -------------------------------------------------------------------------

        "a case in error or killed is a failure, whatever it recorded" {
            val events = listOf(userMessage("hi"), selected, agentSays("almost there"))

            decideOutcome(CaseStatus.ERROR, events) shouldBe Outcome.Failed
            decideOutcome(CaseStatus.KILLED, events) shouldBe Outcome.Failed
            decideOutcome(CaseStatus.ERROR, emptyList()) shouldBe Outcome.Failed
        }

        "a case still running is still running, or at its cost limit when the run is paused" {
            listOf(CaseStatus.CREATED, CaseStatus.PENDING, CaseStatus.RUNNING).forEach { status ->
                decideOutcome(status, listOf(userMessage("hi"))) shouldBe Outcome.StillRunning
                decideOutcome(status, listOf(userMessage("hi")), costPaused = true) shouldBe Outcome.CostLimit
            }
        }

        "a status event or a warning in the log changes nothing" {
            val outcome =
                idle(
                    userMessage("hi"),
                    selected,
                    CaseStatusEvent(metadata = EntityMetadata(), namespaceId = namespaceId, caseId = caseId, status = CaseStatus.RUNNING),
                    agentSays("Hello."),
                    WarnEvent(namespaceId = namespaceId, caseId = caseId, message = "careful"),
                    finished,
                )

            outcome shouldBe Outcome.Answer("Hello.")
        }

        "every outcome renders to a text that is never empty" {
            val outcomes =
                listOf(
                    Outcome.Answer("a"),
                    Outcome.Question("q"),
                    Outcome.Failed,
                    Outcome.CostLimit,
                    Outcome.StillRunning,
                )

            outcomes.forEach { LumisdataTexts.render(it, link = null).isNotBlank() shouldBe true }
        }

        "the texts that point to the web end with the link of the case, or with a full stop without one" {
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"

            listOf(Outcome.Failed, Outcome.CostLimit, Outcome.StillRunning).forEach { outcome ->
                LumisdataTexts.render(outcome, link = null).endsWith("on the web.") shouldBe true
                LumisdataTexts.render(outcome, link = link).endsWith("on the web: $link") shouldBe true
            }
        }
    })
