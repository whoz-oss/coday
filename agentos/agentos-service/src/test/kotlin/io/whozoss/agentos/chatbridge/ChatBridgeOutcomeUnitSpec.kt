package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.datatest.withData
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

            outcome shouldBe Outcome.Answer("Room A is booked.", "Astra")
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
            val sentence =
                "Which room?\n\nAstra needs your answer to continue. You'll find this conversation in Astra on Whoz."

            texts.render(outcome, link = null) shouldBe sentence
            texts.render(outcome, link = link) shouldBe "$sentence\n$link"
        }

        "a case in error or killed is a failure, whatever it recorded" {
            val events = listOf(userMessage("hi"), selected, agentSays("almost there"))

            decideOutcome(CaseStatus.ERROR, events) shouldBe Outcome.Failed
            decideOutcome(CaseStatus.KILLED, events) shouldBe Outcome.Failed
            decideOutcome(CaseStatus.ERROR, emptyList()) shouldBe Outcome.Failed
        }

        withData(
            nameFn = { "a case $it is still running, or at its cost limit when the run is paused" },
            CaseStatus.CREATED, CaseStatus.PENDING, CaseStatus.RUNNING,
        ) { status ->
            decideOutcome(status, listOf(userMessage("hi"))) shouldBe Outcome.StillRunning
            decideOutcome(status, listOf(userMessage("hi")), costPaused = true) shouldBe Outcome.CostLimit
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

        withData(
            nameFn = { "the outcome $it renders to a text that is not blank" },
            Outcome.Answer("a"), Outcome.Question("q"), Outcome.Failed, Outcome.CostLimit, Outcome.StillRunning,
        ) { outcome ->
            texts.render(outcome, link = null).isNotBlank() shouldBe true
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
                "Astra paused this request: it reached its cost limit. You can continue it in Astra on Whoz."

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
                "Astra needs your answer to continue. You'll find this conversation in Astra on Whoz."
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
                "Max paused this request: it reached its cost limit. You can continue it in Max on Acme."
            custom.stillRunning shouldBe "Max is still working on your request. You'll find the answer in Max on Acme."
            custom.noAgent shouldBe "No Max agent is available for you in this Acme workspace yet. Please contact your Acme administrator."
            listOf(custom.accountNotFound, custom.accessDenied, custom.continueOnWeb, custom.error, custom.stillRunning, custom.costLimit, custom.noAgent)
                .filter { it.contains("Whoz") || it.contains("Astra") } shouldBe emptyList()
        }

        "a text written by the agent is never altered, whatever it contains" {
            val custom = ChatBridgeTexts(product = "Acme", assistant = "Max")
            val written = "Whoz and Astra say {product} {assistant} \$1"

            custom.render(Outcome.Answer(written), link = null) shouldBe written
            custom.render(Outcome.Question(written), link = null).startsWith(written) shouldBe true
        }

        fun typed(
            type: QuestionType,
            text: String = "Which one?",
            options: List<String>? = null,
            userId: UUID? = null,
        ) = QuestionEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            agentId = agentId,
            agentName = "Astra",
            question = text,
            options = options,
            questionType = type,
            userId = userId,
        )

        fun userAnswer(q: QuestionEvent) = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = q.id, actor = user, answer = "x")

        val me = UUID.fromString(user.id)

        fun classify(vararg events: CaseEvent) = classifyPendingInput(events.toList(), me)

        "the turn starts after the last user answer too: an agent text before it is not this turn's answer" {
            val asked = question("Which room?")
            val outcome = idle(userMessage("book"), selected, agentSays("old"), asked, userAnswer(asked), selected, finished)

            outcome shouldBe Outcome.Failed
        }

        "a question answered on the web, then no agent text, is a failure, not the earlier message" {
            val asked = question("Which room?")

            idle(userMessage("book"), selected, agentSays("earlier"), asked, userAnswer(asked), finished) shouldBe Outcome.Failed
        }

        "an unanswered OAuth question at the end of a handed-back turn is the authorization outcome, never its URL" {
            val outcome = idle(userMessage("connect"), selected, typed(QuestionType.OAUTH_AUTHORIZE, "https://idp.example.com/auth?state=s"), finished)

            outcome shouldBe Outcome.Authorization
            texts.render(outcome, link = null).contains("https://") shouldBe false
        }

        "an agent text after a failed OAuth flow is the answer" {
            val outcome = idle(userMessage("connect"), selected, typed(QuestionType.OAUTH_AUTHORIZE), agentSays("Access was not granted."), finished)

            outcome shouldBe Outcome.Answer("Access was not granted.", "Astra")
        }

        "the classifier: nothing pending is open" {
            classify(userMessage("hi"), selected, agentSays("hello"), finished) shouldBe PendingInput.Open
            classify() shouldBe PendingInput.Open
        }

        "the classifier: a question of an earlier turn is stale" {
            classify(userMessage("a"), selected, question("Which?"), finished, userMessage("b"), selected, agentSays("ok"), finished) shouldBe PendingInput.Open
        }

        "the classifier: a question the agent wrote after is not pending" {
            classify(userMessage("a"), selected, question("Which?"), agentSays("I picked"), finished) shouldBe PendingInput.Open
        }

        "the classifier: an OAuth question never blocks, nor after a finished turn" {
            classify(userMessage("a"), selected, typed(QuestionType.OAUTH_AUTHORIZE), finished) shouldBe PendingInput.Open
            classify(userMessage("a"), selected, typed(QuestionType.OAUTH_AUTHORIZE), agentSays("failed"), finished) shouldBe PendingInput.Open
        }

        "the classifier: a confirmation unresolved in an earlier turn blocks, worded by the agent that follows it" {
            val blocked =
                classify(
                    userMessage("delete"),
                    selected,
                    pending(),
                    agentSays("Delete report.md?"),
                    finished,
                    userMessage("hello?"),
                    selected,
                    agentSays("..."),
                    finished,
                )

            blocked shouldBe PendingInput.Blocked(Outcome.Question("Delete report.md?", "Astra"))
        }

        "the classifier: a resolved confirmation does not block" {
            val confirmation = pending()
            classify(
                userMessage("delete"),
                selected,
                confirmation,
                ConfirmationResolvedEvent(namespaceId = namespaceId, caseId = caseId, pendingEventId = confirmation.id, confirmed = false),
                finished,
            ) shouldBe PendingInput.Open
        }

        withData(
            nameFn = { "the classifier: a $it question unresolved after the user's turn blocks, options listed (D7)" },
            QuestionType.SINGLE_CHOICE, QuestionType.OPEN_CHOICE,
        ) { type ->
            classify(userMessage("book"), selected, typed(type, "Which room?", listOf("A", "B")), finished) shouldBe
                PendingInput.Blocked(Outcome.Question("Which room?\n\n- A\n- B", "Astra"))
        }

        "the classifier: an answered choice question does not block" {
            val asked = typed(QuestionType.SINGLE_CHOICE, options = listOf("A"))
            classify(userMessage("book"), selected, asked, AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = agent, answer = "A"), finished) shouldBe
                PendingInput.Open
        }

        "the classifier: a free-text question for this user or for nobody is answered by the message" {
            val forNobody = typed(QuestionType.FREE_TEXT, "Which room?")
            val forMe = typed(QuestionType.FREE_TEXT, "Which room?", userId = me)

            classify(userMessage("book"), selected, forNobody, finished) shouldBe PendingInput.AnswerTo(forNobody)
            classify(userMessage("book"), selected, forMe, finished) shouldBe PendingInput.AnswerTo(forMe)
        }

        "the classifier: the latest of several free-text questions is answered" {
            val first = typed(QuestionType.FREE_TEXT, "One?")
            val second = typed(QuestionType.FREE_TEXT, "Two?")

            classify(userMessage("go"), selected, first, second, finished) shouldBe PendingInput.AnswerTo(second)
        }

        "the classifier: a free-text question for another user blocks" {
            val other = typed(QuestionType.FREE_TEXT, "Which room?", userId = UUID.randomUUID())

            classify(userMessage("book"), selected, other, finished) shouldBe PendingInput.Blocked(Outcome.Question("Which room?", "Astra"))
        }

        "the classifier: only a user actor opens a turn, an agent-actor answer does not" {
            val asked = typed(QuestionType.FREE_TEXT, "Which room?")
            val byAgent = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = asked.id, actor = agent, answer = "x")
            val other = typed(QuestionType.FREE_TEXT, "Again?")

            classify(userMessage("book"), selected, asked, userAnswer(asked), selected, other, finished) shouldBe PendingInput.AnswerTo(other)
            classify(userMessage("book"), selected, byAgent, other, finished) shouldBe PendingInput.AnswerTo(other)
        }

        "the question and the answer are prefixed with the name of the agent that wrote them" {
            texts.render(Outcome.Answer("Hello.", "Astra"), link = null) shouldBe "[Astra] Hello."
            texts.render(Outcome.Question("Which room?", "Astra"), link = null) shouldBe
                "[Astra] Which room?\n\nAstra needs your answer to continue. You'll find this conversation in Astra on Whoz."
        }

        withData(
            nameFn = { "the confirmation fallback and every sentence of AgentOS carry no prefix, ${if (it == null) "without" else "with"} a link" },
            null, "https://astra.example.com/x",
        ) { link ->
            listOf(
                Outcome.Question(null, "Astra"),
                Outcome.Authorization,
                Outcome.Failed,
                Outcome.CostLimit,
                Outcome.StillRunning,
                Outcome.Busy,
                Outcome.CannotContinue,
            ).filter { texts.render(it, link).startsWith("[") } shouldBe emptyList()
        }

        "no name, an empty one, or one that sanitises to nothing gives no prefix" {
            texts.render(Outcome.Answer("a", null), link = null) shouldBe "a"
            texts.render(Outcome.Answer("a", ""), link = null) shouldBe "a"
            texts.render(Outcome.Answer("a", "   "), link = null) shouldBe "a"
            texts.render(Outcome.Answer("a", "[]"), link = null) shouldBe "a"
        }

        "the name keeps letters, digits, spaces, dash, dot and single underscores: every other character is dropped, whitespace collapsed, length capped at 64" {
            fun prefixOf(name: String) = texts.render(Outcome.Answer("t", name), link = null).removeSuffix(" t")

            prefixOf("x](https://evil)") shouldBe "[xhttpsevil]"
            prefixOf("<!channel>") shouldBe "[channel]"
            prefixOf("@here") shouldBe "[here]"
            prefixOf("Reporter (beta)") shouldBe "[Reporter beta]"
            prefixOf("__bold__") shouldBe "[_bold_]"
            prefixOf("  Zoé   日本 \n b ") shouldBe "[Zoé 日本 b]"
            prefixOf("a".repeat(100)) shouldBe "[" + "a".repeat(64) + "]"
        }

        "the sentences added for conversations are exact, with the link on its own line" {
            texts.render(Outcome.Busy, null) shouldBe
                "Astra is still answering your previous message in this conversation. Please send this one again once it has replied."
            texts.render(Outcome.Authorization, "L") shouldBe
                "Astra needs you to authorize an access to continue. You'll find this conversation in Astra on Whoz.\nL"
            texts.render(Outcome.CannotContinue, null) shouldBe
                "Astra couldn't continue this conversation. You can find it in Astra on Whoz; delete it there to start a new one."
        }
    })
