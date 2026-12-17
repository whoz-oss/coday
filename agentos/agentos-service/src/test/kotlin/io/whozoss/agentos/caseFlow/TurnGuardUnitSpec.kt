package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import java.util.UUID

/** [TurnGuard]: what a message of a channel without buttons may do to a case, whatever the whole log holds. */
class TurnGuardUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agentId = UUID.randomUUID()
        val me = UUID.randomUUID()
        val other = UUID.randomUUID()
        val meActor = Actor(id = me.toString(), displayName = "Me", role = ActorRole.USER)
        val agentActor = Actor(id = agentId.toString(), displayName = "Astra", role = ActorRole.AGENT)

        fun user(text: String = "hi") = MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = meActor, content = listOf(MessageContent.Text(text)))

        fun agentSays(text: String) = MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = agentActor, content = listOf(MessageContent.Text(text)))

        fun question(
            text: String = "Which room?",
            type: QuestionType = QuestionType.FREE_TEXT,
            to: UUID? = null,
            options: List<String>? = null,
        ) = QuestionEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            agentId = agentId,
            agentName = "Astra",
            question = text,
            questionType = type,
            userId = to,
            options = options,
        )

        fun answerOf(q: QuestionEvent) = q.createAnswer(meActor, "Room A")

        fun pending() =
            PendingConfirmationEvent(namespaceId = namespaceId, caseId = caseId, toolRequestId = "c1", toolName = "FILES__remove", inputJson = "{}")

        fun finished() = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Astra")

        fun check(vararg events: CaseEvent) = TurnGuard.check(events.toList(), me)

        "an empty log, or a log of plain turns, is open" {
            check() shouldBe TurnGuard.Open
            check(user(), agentSays("done"), finished(), user("again"), agentSays("done again"), finished()) shouldBe TurnGuard.Open
        }

        "an unresolved confirmation blocks, with the wording the agent wrote after it" {
            check(user(), pending(), agentSays("Delete the file?"), finished()) shouldBe
                TurnGuard.Blocked(TurnGuard.Reason.CONFIRMATION, "Delete the file?", "Astra")
        }

        "a blocked question or confirmation names the author of its text: the asker, or the agent message that words the confirmation" {
            val reporter = Actor(id = UUID.randomUUID().toString(), displayName = "Reporter", role = ActorRole.AGENT)
            val worded = MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = reporter, content = listOf(MessageContent.Text("Delete it?")))

            check(user(), pending(), worded, finished()) shouldBe TurnGuard.Blocked(TurnGuard.Reason.CONFIRMATION, "Delete it?", "Reporter")
            check(user(), question("Pick", QuestionType.SINGLE_CHOICE, options = listOf("A")).copy(agentName = "Planner"), finished()) shouldBe
                TurnGuard.Blocked(TurnGuard.Reason.CHOICE, "Pick\n\n- A", "Planner")
            check(user(), question(to = other).copy(agentName = "Booker"), finished()) shouldBe TurnGuard.Blocked(TurnGuard.Reason.OTHER_USER, "Which room?", "Booker")
        }

        "an authorization or a confirmation without wording blocks with no text and no author" {
            check(user(), question("https://idp/authorize", QuestionType.OAUTH_AUTHORIZE).copy(agentName = "Calendar"), finished()) shouldBe
                TurnGuard.Blocked(TurnGuard.Reason.OAUTH, null, null)
            check(user(), pending(), finished()) shouldBe TurnGuard.Blocked(TurnGuard.Reason.CONFIRMATION, null, null)
        }

        "an unresolved confirmation without agent wording blocks with no text" {
            check(user(), pending(), finished()) shouldBe TurnGuard.Blocked(TurnGuard.Reason.CONFIRMATION, null)
        }

        "a resolved confirmation does not block" {
            val p = pending()
            val resolved = ConfirmationResolvedEvent(namespaceId = namespaceId, caseId = caseId, pendingEventId = p.id, confirmed = true)

            check(user(), p, resolved, agentSays("done"), finished()) shouldBe TurnGuard.Open
        }

        "a confirmation from the start of a long log still blocks: the whole log is read, not the last turn" {
            check(user(), pending(), finished(), user("2"), agentSays("a"), finished(), user("3"), agentSays("b"), finished()) shouldBe
                TurnGuard.Blocked(TurnGuard.Reason.CONFIRMATION, null)
        }

        "an unanswered single or open choice question blocks, rendered with its options" {
            listOf(QuestionType.SINGLE_CHOICE, QuestionType.OPEN_CHOICE).forEach { type ->
                check(user(), question("Pick one", type, options = listOf("A", "B")), finished()) shouldBe
                    TurnGuard.Blocked(TurnGuard.Reason.CHOICE, "Pick one\n\n- A\n- B", "Astra")
            }
        }

        "an unanswered OAuth question blocks, and its authorization URL is not shown" {
            check(user(), question("https://idp.example.com/authorize?x=1", QuestionType.OAUTH_AUTHORIZE), finished()) shouldBe
                TurnGuard.Blocked(TurnGuard.Reason.OAUTH, null)
        }

        "an answered choice or OAuth question does not block" {
            listOf(QuestionType.SINGLE_CHOICE, QuestionType.OPEN_CHOICE, QuestionType.OAUTH_AUTHORIZE).forEach { type ->
                val q = question("Pick", type, options = listOf("A"))

                check(user(), q, answerOf(q), agentSays("ok"), finished()) shouldBe TurnGuard.Open
            }
        }

        "an unanswered free-text question addressed to another user blocks" {
            check(user(), question(to = other), finished()) shouldBe TurnGuard.Blocked(TurnGuard.Reason.OTHER_USER, "Which room?", "Astra")
        }

        "an unanswered free-text question addressed to this user, or to nobody, is answered by the message" {
            val mine = question(to = me)
            val anyone = question()

            check(user(), mine, finished()) shouldBe TurnGuard.AnswerTo(mine)
            check(user(), anyone, finished()) shouldBe TurnGuard.AnswerTo(anyone)
        }

        "with several unanswered free-text questions for this user, the latest is answered" {
            val first = question("one")
            val second = question("two")

            check(user(), first, second, finished()) shouldBe TurnGuard.AnswerTo(second)
        }

        "an unanswered question for another user blocks even when one for this user is open too" {
            check(user(), question("mine", to = me), question("hers", to = other), finished()) shouldBe
                TurnGuard.Blocked(TurnGuard.Reason.OTHER_USER, "hers", "Astra")
        }

        "a blocking question wins over an answerable one" {
            check(user(), question("free"), question("Pick", QuestionType.SINGLE_CHOICE, options = listOf("A")), finished()) shouldBe
                TurnGuard.Blocked(TurnGuard.Reason.CHOICE, "Pick\n\n- A", "Astra")
        }

        "a question answered earlier is not answered again" {
            val q = question()

            check(user(), q, answerOf(q), agentSays("done"), finished()) shouldBe TurnGuard.Open
        }

        "a user who is not a UUID is not addressed by any question: a question for someone blocks, one for nobody is answered" {
            val anyone = question()

            TurnGuard.check(listOf(user(), question(to = other)), null) shouldBe TurnGuard.Blocked(TurnGuard.Reason.OTHER_USER, "Which room?", "Astra")
            TurnGuard.check(listOf(user(), anyone), null) shouldBe TurnGuard.AnswerTo(anyone)
        }

        "an AnswerEvent of another question does not answer this one" {
            val q = question()
            val unrelated = AnswerEvent(namespaceId = namespaceId, caseId = caseId, questionId = UUID.randomUUID(), actor = meActor, answer = "x")

            check(user(), q, unrelated) shouldBe TurnGuard.AnswerTo(q)
        }
    })
