package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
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
 * [decideOutcome]: what is said once the first turn of a case handed back. Events are built the way a real turn records
 * them.
 */
class ChatBridgeOutcomeUnitSpec :
    StringSpec({
        val texts = ChatBridgeTexts(product = "Whoz", assistant = "Astra")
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

            outcome shouldBe Outcome.Question(null)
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

        "the invitation to the web follows a question after a blank line, and the link only after the full sentence" {
            val outcome = Outcome.Question("Which room?")
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence =
                "Which room?\n\nAstra needs your answer to continue. You'll find this conversation in Astra on Whoz.\n" +
                    "Conversation history isn't available in chat yet: each message starts a new conversation."

            texts.render(outcome, link = null) shouldBe sentence
            texts.render(outcome, link = link) shouldBe "$sentence\n$link"
        }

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

            outcomes.forEach { texts.render(it, link = null).isNotBlank() shouldBe true }
        }

        "a failure renders the error sentence exactly, with the link on its own line after it" {
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence = "Astra couldn't process your request. Please try again, or find the conversation in Astra on Whoz."

            texts.render(Outcome.Failed, link = null) shouldBe sentence
            texts.render(Outcome.Failed, link = link) shouldBe "$sentence\n$link"
        }

        "a cost limit renders its own derived sentence, not the error, with the link on its own line after it" {
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence =
                "Astra paused this request: it reached its cost limit. " +
                    "You can continue it in Astra on Whoz, or send a new message to start a new conversation."

            texts.render(Outcome.CostLimit, link = null) shouldBe sentence
            texts.render(Outcome.CostLimit, link = link) shouldBe "$sentence\n$link"
            texts.render(Outcome.CostLimit, link = null) shouldNotBe texts.render(Outcome.Failed, link = null)
        }

        "a case still running renders the derived still-running sentence exactly, with the link on its own line after it" {
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence = "Astra is still working on your request. You'll find the answer in Astra on Whoz."

            texts.render(Outcome.StillRunning, link = null) shouldBe sentence
            texts.render(Outcome.StillRunning, link = link) shouldBe "$sentence\n$link"
        }

        "the answer of the agent is posted as written, never with a link" {
            texts.render(Outcome.Answer("You have 3 missions."), link = "https://astra.example.com/x") shouldBe
                "You have 3 missions."
        }

        "the confirmation fallback is derived, and is followed by the invitation to continue" {
            texts.render(Outcome.Question(null), link = null) shouldBe
                "Astra needs your confirmation to continue.\n\n" +
                "Astra needs your answer to continue. You'll find this conversation in Astra on Whoz.\n" +
                "Conversation history isn't available in chat yet: each message starts a new conversation."
        }

        "the work-in-progress notice is a derived text, and only a question carries it" {
            texts.wipNotice shouldBe "Conversation history isn't available in chat yet: each message starts a new conversation."
            listOf(Outcome.Answer("a"), Outcome.Failed, Outcome.CostLimit, Outcome.StillRunning).forEach {
                texts.render(it, link = "https://astra.example.com/x").contains(texts.wipNotice) shouldBe false
            }
        }

        // Literal copies of the sentences of WZ-36398: rewording one of them must fail the build, not pass silently.
        "the four sentences of the ticket are unchanged, character for character, with user for account" {
            texts.accountNotFound shouldBe
                "I couldn't find a Whoz user matching your email address. Open Astra in Whoz once, or contact your Whoz administrator."
            texts.accessDenied shouldBe
                "You don't have access to Astra in this Whoz workspace. Please contact your Whoz administrator."
            texts.continueOnWeb shouldBe
                "Astra needs your answer to continue. You'll find this conversation in Astra on Whoz."
            texts.error shouldBe
                "Astra couldn't process your request. Please try again, or find the conversation in Astra on Whoz."
            texts.bridgeMisconfigured shouldBe
                "This chat integration is not configured correctly. Please contact your Whoz administrator."
            texts.noAgent shouldBe
                "No Astra agent is available for you in this Whoz workspace yet. Please contact your Whoz administrator."
        }

        "the product and assistant names are substituted in every sentence, and only there" {
            val custom = ChatBridgeTexts(product = "Acme", assistant = "Max")

            custom.accountNotFound shouldBe
                "I couldn't find a Acme user matching your email address. Open Max in Acme once, or contact your Acme administrator."
            custom.accessDenied shouldBe
                "You don't have access to Max in this Acme workspace. Please contact your Acme administrator."
            custom.costLimit shouldBe
                "Max paused this request: it reached its cost limit. " +
                "You can continue it in Max on Acme, or send a new message to start a new conversation."
            custom.stillRunning shouldBe "Max is still working on your request. You'll find the answer in Max on Acme."
            custom.noAgent shouldBe "No Max agent is available for you in this Acme workspace yet. Please contact your Acme administrator."
            listOf(custom.accountNotFound, custom.accessDenied, custom.continueOnWeb, custom.error, custom.stillRunning, custom.costLimit, custom.noAgent)
                .forEach { (it.contains("Whoz") || it.contains("Astra")) shouldBe false }
        }

        "equal product and assistant names are not repeated, different names keep both" {
            val same = ChatBridgeTexts(product = "Coday", assistant = "Coday")

            same.accountNotFound shouldBe
                "I couldn't find a Coday user matching your email address. Open Coday once, or contact your Coday administrator."
            same.continueOnWeb shouldBe "Coday needs your answer to continue. You'll find this conversation in Coday."
            same.error shouldBe "Coday couldn't process your request. Please try again, or find the conversation in Coday."
            same.stillRunning shouldBe "Coday is still working on your request. You'll find the answer in Coday."
            same.costLimit shouldBe
                "Coday paused this request: it reached its cost limit. " +
                "You can continue it in Coday, or send a new message to start a new conversation."
            texts.accountNotFound.contains("Open Astra in Whoz once") shouldBe true
            texts.continueOnWeb.endsWith("in Astra on Whoz.") shouldBe true
        }

        "a text written by the agent is never altered, whatever it contains" {
            val custom = ChatBridgeTexts(product = "Acme", assistant = "Max")
            val written = "Whoz and Astra say {product} {assistant} \$1"

            custom.render(Outcome.Answer(written), link = null) shouldBe written
            custom.render(Outcome.Question(written), link = null).startsWith(written) shouldBe true
        }
    })
