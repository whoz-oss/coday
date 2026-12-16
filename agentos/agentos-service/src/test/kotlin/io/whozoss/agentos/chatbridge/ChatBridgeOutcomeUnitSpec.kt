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
import io.whozoss.agentos.sdk.caseEvent.QuestionType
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

        /** The turn that started at the last user message of [events], which is what a single-turn log means. */
        fun anchorOf(events: List<CaseEvent>): UUID = events.lastOrNull { it is MessageEvent && it.actor.role == ActorRole.USER }?.id ?: UUID.randomUUID()

        fun idle(vararg events: CaseEvent): Outcome = decideOutcome(CaseStatus.IDLE, events.toList(), anchorOf(events.toList()))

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

            outcome shouldBe Outcome.Answer("You have **3** missions.", "Astra")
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

            outcome shouldBe Outcome.Answer("First.\nSecond.", "Astra")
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

        // ---- the reply window: from the anchor to the next user message or answer ----

        "the reply is the one of the turn of the anchor, never the one of an earlier turn" {
            val first = userMessage("first")
            val second = userMessage("second")
            val events = listOf(first, selected, agentSays("answer one"), finished, second, selected, agentSays("answer two"), finished)

            decideOutcome(CaseStatus.IDLE, events, second.id) shouldBe Outcome.Answer("answer two", "Astra")
            decideOutcome(CaseStatus.IDLE, events, first.id) shouldBe Outcome.Answer("answer one", "Astra")
        }

        "a message posted on the web while the turn runs, before the reply, does not change what the chat receives" {
            val mine = userMessage("from slack")
            val web = userMessage("from the web, mid-turn")
            val events = listOf(mine, selected, running, web, agentSays("the reply"), finished)

            decideOutcome(CaseStatus.IDLE, events, mine.id) shouldBe Outcome.Failed
        }

        "what the agent said before a web message mid-turn is still the reply of the turn" {
            val mine = userMessage("from slack")
            val events = listOf(mine, selected, running, agentSays("the reply"), userMessage("from the web"), agentSays("answer to the web"), finished)

            decideOutcome(CaseStatus.IDLE, events, mine.id) shouldBe Outcome.Answer("the reply", "Astra")
        }

        "an answer of a person ends the window as a user message does" {
            val mine = userMessage("from slack")
            val asked = question("Which?")
            val webAnswer = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = user, answer = "B")
            val events = listOf(mine, selected, agentSays("working"), webAnswer, agentSays("after the answer"), finished)

            decideOutcome(CaseStatus.IDLE, events, mine.id) shouldBe Outcome.Answer("working", "Astra")
        }

        "when the anchor is an answer, the reply is what follows that answer" {
            val asked = question("Which room?")
            val answer = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = user, answer = "Room A")
            val events = listOf(userMessage("book a room"), selected, asked, finished, answer, selected, agentSays("Room A is booked."), finished)

            decideOutcome(CaseStatus.IDLE, events, answer.id) shouldBe Outcome.Answer("Room A is booked.", "Astra")
        }

        "a question answered by a later event of the log is not pending, wherever it was asked" {
            val mine = userMessage("book a room")
            val asked = question("Which room?")
            val answer = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = user, answer = "A")

            decideOutcome(CaseStatus.IDLE, listOf(mine, selected, asked, finished, answer), mine.id) shouldBe Outcome.Failed
        }

        "an anchor that is not in the log has no reply: a failure, never the reply of another turn" {
            val events = listOf(userMessage("other"), selected, agentSays("someone else's reply"), finished)

            decideOutcome(CaseStatus.IDLE, events, UUID.randomUUID()) shouldBe Outcome.Failed
        }

        "the window is empty when the turn left nothing after the anchor: a failure at once" {
            val mine = userMessage("hi")

            decideOutcome(CaseStatus.IDLE, listOf(mine), mine.id) shouldBe Outcome.Failed
            replyWindow(listOf(mine), mine.id) shouldBe emptyList()
        }

        "the window holds the events after the anchor up to the next user message, excluding both" {
            val mine = userMessage("one")
            val next = userMessage("two")
            val reply = agentSays("r")

            replyWindow(listOf(userMessage("zero"), mine, selected, reply, finished, next, selected), mine.id) shouldBe listOf(selected, reply, finished)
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

            outcome shouldBe Outcome.Question("I am about to delete report.md. Do you confirm?", "Astra")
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

            outcome shouldBe Outcome.Answer("Done, the report is deleted.", "Astra")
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

            outcome shouldBe Outcome.Question("Which room?\n\n- Room A\n- Room B", "Astra")
        }

        "an unanswered question without options is posted as it is" {
            val outcome = idle(userMessage("book a room"), selected, question("Which room?"), finished)

            outcome shouldBe Outcome.Question("Which room?", "Astra")
        }

        "blank options are not listed" {
            val outcome = idle(userMessage("book a room"), selected, question("Which room?", options = listOf("", "  ")), finished)

            outcome shouldBe Outcome.Question("Which room?", "Astra")
        }

        "an answered question is not a question any more: the turn that follows its answer is read from the answer" {
            val asked = question("Which room?")
            val answer = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = user, answer = "Room A")
            val events = listOf(userMessage("book a room"), selected, asked, finished, answer, selected, agentSays("Room A is booked."), finished)

            decideOutcome(CaseStatus.IDLE, events, answer.id) shouldBe Outcome.Answer("Room A is booked.", "Astra")
            // The turn of the first message ended at the question, which the answer has since closed: nothing is pending, no reply.
            decideOutcome(CaseStatus.IDLE, events, events.first().id) shouldBe Outcome.Failed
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

            outcome shouldBe Outcome.Answer("No answer needed, I picked Room A.", "Astra")
        }

        "the invitation to the web follows a question after a blank line, and the link only after the full sentence" {
            val outcome = Outcome.Question("Which room?")
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence = "Which room?\n\nAstra needs your answer to continue. You'll find this conversation in Astra on Whoz."

            texts.render(outcome, link = null) shouldBe sentence
            texts.render(outcome, link = link) shouldBe "$sentence\n$link"
        }

        // ---- an authorization question: its URL is never posted ----

        fun oauth(url: String) = question(url).copy(questionType = QuestionType.OAUTH_AUTHORIZE)

        fun oauthBy(
            agentName: String,
            url: String,
        ) = question(url).copy(agentName = agentName, questionType = QuestionType.OAUTH_AUTHORIZE)

        "an unanswered OAuth question in the reply window is the authorization sentence, and its URL is never posted" {
            val url = "https://idp.example.com/authorize?client_id=c&state=STATE-1234&code_challenge=PKCE-5678&redirect_uri=https%3A%2F%2Fa"
            val outcome = idle(userMessage("read my calendar"), selected, oauth(url), finished)

            outcome shouldBe Outcome.Authorization
            val posted = texts.render(outcome, link = null)
            posted shouldBe "Astra needs you to authorize an access to continue. You'll find this conversation in Astra on Whoz."
            listOf("https", "idp.example.com", "STATE-1234", "PKCE-5678", "client_id").forEach { posted.contains(it) shouldBe false }
        }

        "an answered OAuth question is an ordinary turn: the reply is posted" {
            val asked = oauth("https://idp.example.com/authorize?state=S")
            val answer = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = user, answer = "OAuth authorization completed")
            val events = listOf(userMessage("read my calendar"), selected, asked, finished, answer, selected, agentSays("You have 2 meetings."), finished)

            decideOutcome(CaseStatus.IDLE, events, answer.id) shouldBe Outcome.Answer("You have 2 meetings.", "Astra")
        }

        "an OAuth question the agent went on from is not pending, and a choice question still renders its options" {
            idle(userMessage("hi"), selected, oauth("https://idp.example.com/a"), agentSays("Done without it."), finished) shouldBe Outcome.Answer("Done without it.", "Astra")
            idle(userMessage("hi"), selected, question("Pick", options = listOf("A", "B")), finished) shouldBe Outcome.Question("Pick\n\n- A\n- B", "Astra")
        }

        "the authorization text is one self-contained sentence pair, without the invitation of a question repeated after it" {
            texts.render(Outcome.Authorization, link = null).contains(texts.continueOnWeb) shouldBe false
            texts.render(Outcome.Authorization, link = null).split("\n").size shouldBe 1
        }

        "the authorization sentence takes the link on its own line after it, only when there is one" {
            texts.render(Outcome.Authorization, link = "https://astra.example.com/x") shouldBe
                "Astra needs you to authorize an access to continue. You'll find this conversation in Astra on Whoz.\nhttps://astra.example.com/x"
        }

        "the stuck sentence is derived: it does not ask to try again, and takes the link on its own line after it" {
            val sentence = "Astra's previous request in this conversation did not finish. Open the conversation in Astra on Whoz to continue it."

            texts.render(Outcome.Stuck, link = null) shouldBe sentence
            texts.render(Outcome.Stuck, link = "https://astra.example.com/x") shouldBe "$sentence\nhttps://astra.example.com/x"
            sentence.contains("try again") shouldBe false
        }

        // The case link is optional: an instance may not know the URL of the web app. No text may refer to one.
        "every text posted to the chat reads complete without a link: none mentions a link, below, here, click or an address" {
            val outcomes =
                listOf(
                    Outcome.Question("Which room?"),
                    Outcome.Question(null),
                    Outcome.Authorization,
                    Outcome.Failed,
                    Outcome.CostLimit,
                    Outcome.StillRunning,
                    Outcome.ConversationEnded,
                    Outcome.Stuck,
                )
            val sentences =
                outcomes.map { texts.render(it, link = null) } +
                    listOf(
                        texts.accountNotFound,
                        texts.accessDenied,
                        texts.continueOnWeb,
                        texts.error,
                        texts.bridgeMisconfigured,
                        texts.noAgent,
                        texts.stillRunning,
                        texts.costLimit,
                        texts.confirmationFallback,
                        texts.deleteConversation,
                        texts.authorizationFallback,
                        texts.stuck,
                    )

            sentences.forEach { text ->
                listOf("link", "below", "click", "http", "here").forEach { word ->
                    Regex("\\b$word", RegexOption.IGNORE_CASE).containsMatchIn(text) shouldBe false
                }
                text.isNotBlank() shouldBe true
            }
        }

        // ---- the name of the agent in front of what it wrote ----

        fun agentNamed(name: String) = Actor(id = UUID.randomUUID().toString(), displayName = name, role = ActorRole.AGENT)

        fun says(
            who: Actor,
            text: String,
        ) = MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = who, content = listOf(MessageContent.Text(text)))

        "the name of the answer is the author of the message that is posted, not the first agent of the window and not the selected one" {
            val router = agentNamed("Router")
            val analyst = agentNamed("Analyst")
            val mine = userMessage("hi")

            val outcome = decideOutcome(CaseStatus.IDLE, listOf(mine, selected, says(router, "Handing over."), says(analyst, "The analysis."), finished), mine.id)

            outcome shouldBe Outcome.Answer("The analysis.", "Analyst")
            texts.render(outcome, link = null) shouldBe "[Analyst] The analysis."
        }

        "an agent message without text is not the one posted: the name is the one of the last message that has text" {
            val a = agentNamed("Writer")
            val b = agentNamed("Silent")
            val mine = userMessage("hi")
            val silent = MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = b, content = listOf(MessageContent.Image(content = "x", mimeType = "image/png")))

            decideOutcome(CaseStatus.IDLE, listOf(mine, selected, says(a, "Words."), silent, finished), mine.id) shouldBe Outcome.Answer("Words.", "Writer")
        }

        "an unanswered question is named after the agent that asked it, and the wording of a confirmation after the agent message that words it" {
            val mine = userMessage("do it")
            val asker = QuestionEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Booker", question = "Which room?")

            decideOutcome(CaseStatus.IDLE, listOf(mine, selected, asker, finished), mine.id) shouldBe Outcome.Question("Which room?", "Booker")
            decideOutcome(CaseStatus.IDLE, listOf(mine, selected, pending(), says(agentNamed("Reporter"), "Delete report.md?"), finished), mine.id) shouldBe
                Outcome.Question("Delete report.md?", "Reporter")
        }

        "a confirmation without wording has no author: nothing to prefix" {
            val mine = userMessage("do it")

            decideOutcome(CaseStatus.IDLE, listOf(mine, selected, pending(), finished), mine.id) shouldBe Outcome.Question(null, null)
        }

        "a question is posted as the prefixed wording, then the invitation to the web unprefixed" {
            texts.render(Outcome.Question("Which room?", "Booker"), link = null) shouldBe "[Booker] Which room?\n\n${texts.continueOnWeb}"
            texts.render(Outcome.Question("Which room?", "Booker"), link = "https://a.example/x") shouldBe "[Booker] Which room?\n\n${texts.continueOnWeb}\nhttps://a.example/x"
            texts.render(Outcome.Question("Which room?\n\n- A\n- B", "Booker"), link = null) shouldBe "[Booker] Which room?\n\n- A\n- B\n\n${texts.continueOnWeb}"
        }

        "a question without wording is AgentOS's own sentence: never prefixed, whatever the name" {
            texts.render(Outcome.Question(null, "Booker"), link = null) shouldBe "${texts.confirmationFallback}\n\n${texts.continueOnWeb}"
        }

        "an unanswered OAuth question is system text: the authorization sentence, with no prefix, whoever asked" {
            val mine = userMessage("read my calendar")
            val asker = oauthBy("Calendar", "https://idp.example.com/authorize?state=S")

            val outcome = decideOutcome(CaseStatus.IDLE, listOf(mine, selected, asker, finished), mine.id)

            outcome shouldBe Outcome.Authorization
            texts.render(outcome, link = null).startsWith("[") shouldBe false
            texts.render(outcome, link = null).contains("Calendar") shouldBe false
        }

        "applying the render to an answer that already carries its prefix keeps one prefix, for the posted reply and for a replayed one" {
            val once = texts.render(Outcome.Answer("Hello.", "Astra"), link = null)

            texts.render(Outcome.Answer(once, "Astra"), link = null) shouldBe once
            once shouldBe "[Astra] Hello."
        }

        // The prefix belongs to what an agent wrote and to nothing else: no text of AgentOS starts with a bracket.
        "no text AgentOS writes itself is prefixed or carries a bracketed name: every system outcome and fixed text, with and without a link" {
            val links = listOf(null, "https://astra.example.com/agentos/home?ns=n&case=c")
            val system =
                listOf(
                    Outcome.Failed,
                    Outcome.CostLimit,
                    Outcome.StillRunning,
                    Outcome.ConversationEnded,
                    Outcome.Stuck,
                    Outcome.Authorization,
                    Outcome.Question(null, "Booker"),
                    Outcome.Question(null, null),
                )
            val fixed =
                listOf(
                    texts.accountNotFound,
                    texts.accessDenied,
                    texts.continueOnWeb,
                    texts.error,
                    texts.bridgeMisconfigured,
                    texts.noAgent,
                    texts.stillRunning,
                    texts.costLimit,
                    texts.confirmationFallback,
                    texts.deleteConversation,
                    texts.authorizationFallback,
                    texts.stuck,
                )

            (links.flatMap { link -> system.map { texts.render(it, link) } } + fixed).forEach { text ->
                text.startsWith("[") shouldBe false
                Regex("\\[[^\\]]+\\]").containsMatchIn(text) shouldBe false
            }
        }

        "a case in error or killed is a failure, whatever it recorded" {
            val events = listOf(userMessage("hi"), selected, agentSays("almost there"))

            decideOutcome(CaseStatus.ERROR, events, anchorOf(events)) shouldBe Outcome.Failed
            decideOutcome(CaseStatus.KILLED, events, anchorOf(events)) shouldBe Outcome.Failed
            decideOutcome(CaseStatus.ERROR, emptyList(), UUID.randomUUID()) shouldBe Outcome.Failed
        }

        "a case still running is still running, or at its cost limit when the run is paused" {
            listOf(CaseStatus.CREATED, CaseStatus.PENDING, CaseStatus.RUNNING).forEach { status ->
                decideOutcome(status, listOf(userMessage("hi")), UUID.randomUUID()) shouldBe Outcome.StillRunning
                decideOutcome(status, listOf(userMessage("hi")), UUID.randomUUID(), costPaused = true) shouldBe Outcome.CostLimit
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

            outcome shouldBe Outcome.Answer("Hello.", "Astra")
        }

        "every outcome renders to a text that is never empty" {
            val outcomes =
                listOf(
                    Outcome.Answer("a"),
                    Outcome.Question("q"),
                    Outcome.Failed,
                    Outcome.CostLimit,
                    Outcome.StillRunning,
                    Outcome.ConversationEnded,
                    Outcome.Stuck,
                    Outcome.Authorization,
                )

            outcomes.forEach { texts.render(it, link = null).isNotBlank() shouldBe true }
        }

        "a failure renders the error sentence exactly, with the link on its own line after it" {
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence = "Astra couldn't process your request. Please try again, or find the conversation in Astra on Whoz."

            texts.render(Outcome.Failed, link = null) shouldBe sentence
            texts.render(Outcome.Failed, link = link) shouldBe "$sentence\n$link"
        }

        "a cost limit renders its own derived sentence, not the error, and does not offer a new conversation: none starts" {
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence = "Astra paused this request: it reached its cost limit. You can continue it in Astra on Whoz."

            texts.render(Outcome.CostLimit, link = null) shouldBe sentence
            texts.render(Outcome.CostLimit, link = link) shouldBe "$sentence\n$link"
            texts.render(Outcome.CostLimit, link = null) shouldNotBe texts.render(Outcome.Failed, link = null)
            texts.render(Outcome.CostLimit, link = null).contains("new message") shouldBe false
            texts.render(Outcome.CostLimit, link = null).contains("new conversation") shouldBe false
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
                "Astra needs your answer to continue. You'll find this conversation in Astra on Whoz."
        }

        "the temporary notice about conversation history is gone: no text of AgentOS mentions it, and no outcome renders it" {
            ChatBridgeTexts::class.java.declaredFields.none { it.name.contains("wip", ignoreCase = true) } shouldBe true
            listOf(Outcome.Answer("a"), Outcome.Question("q"), Outcome.Question(null), Outcome.Failed, Outcome.CostLimit, Outcome.StillRunning, Outcome.ConversationEnded)
                .forEach { texts.render(it, link = "https://astra.example.com/x").contains("starts a new conversation") shouldBe false }
        }

        "an ended conversation tells the user to delete it on the web to start a new one, with the link on its own line after it" {
            val link = "https://astra.example.com/agentos/home?ns=n&case=c"
            val sentence = "Astra can't continue this conversation. Delete it in Astra on Whoz, then send a new message to start a new one."

            texts.render(Outcome.ConversationEnded, link = null) shouldBe sentence
            texts.render(Outcome.ConversationEnded, link = link) shouldBe "$sentence\n$link"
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
            custom.costLimit shouldBe "Max paused this request: it reached its cost limit. You can continue it in Max on Acme."
            custom.stillRunning shouldBe "Max is still working on your request. You'll find the answer in Max on Acme."
            custom.noAgent shouldBe "No Max agent is available for you in this Acme workspace yet. Please contact your Acme administrator."
            listOf(custom.accountNotFound, custom.accessDenied, custom.continueOnWeb, custom.error, custom.stillRunning, custom.costLimit, custom.noAgent)
                .forEach { (it.contains("Whoz") || it.contains("Astra")) shouldBe false }
        }

        "a text written by the agent is never altered, whatever it contains" {
            val custom = ChatBridgeTexts(product = "Acme", assistant = "Max")
            val written = "Whoz and Astra say {product} {assistant} \$1"

            custom.render(Outcome.Answer(written), link = null) shouldBe written
            custom.render(Outcome.Question(written), link = null).startsWith(written) shouldBe true
        }
    })
