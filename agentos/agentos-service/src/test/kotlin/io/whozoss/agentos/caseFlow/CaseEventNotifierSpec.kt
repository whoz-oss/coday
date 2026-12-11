package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.notification.NotificationIds
import io.whozoss.agentos.notification.NotificationResolver
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.notification.NotificationEvent
import io.whozoss.agentos.sdk.notification.NotificationEventPublisher
import io.whozoss.agentos.sdk.notification.NotificationPublishReceipt
import tools.jackson.databind.ObjectMapper
import java.util.UUID

class CaseEventNotifierSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val ownerActor = Actor(owner.toString(), "Owner", ActorRole.USER)
        val agentId = UUID.randomUUID()

        class Fixture(
            failPublisher: Boolean = false,
        ) {
            val events = mutableListOf<NotificationEvent>()
            val resolved = mutableListOf<String>()
            val cases = InMemoryCaseRepository()
            val resolver = NotificationResolver { key -> resolved.add(key).let { 1 } }
            val publisher =
                NotificationEventPublisher { event ->
                    check(!failPublisher) { "store down" }
                    events += event
                    NotificationPublishReceipt(UUID.randomUUID(), duplicate = false)
                }
            val notifier = CaseEventNotifier(publisher, resolver, cases, ObjectMapper())

            fun newCase(
                title: String = "Roadmap",
                parent: Case? = null,
            ): Case = cases.save(Case(namespaceId = namespaceId, title = title, parentCaseId = parent?.id))
        }

        fun message(
            caseId: UUID,
            actor: Actor = ownerActor,
            startsAgentTurn: Boolean = true,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = actor,
            content = listOf(MessageContent.Text("hi")),
            startsAgentTurn = startsAgentTurn,
        )

        fun question(
            caseId: UUID,
            text: String = "Which branch?",
            options: List<String>? = null,
            userId: UUID? = null,
            type: QuestionType = QuestionType.FREE_TEXT,
        ) = QuestionEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            agentId = agentId,
            agentName = "Dev",
            question = text,
            options = options,
            questionType = type,
            userId = userId,
        )

        fun finished(caseId: UUID) = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Dev")

        // ----- questions -------------------------------------------------------------------------------------

        "a question notifies the owner of the run, with the variables and the key of the question" {
            val f = Fixture()
            val case = f.newCase()
            val start = message(case.id)
            val q = question(case.id, options = listOf("main", "dev"))

            f.notifier.onStored(q, listOf(start))

            val event = f.events.single()
            event.typeId shouldBe NotificationIds.AGENT_QUESTION
            event.recipientUserId shouldBe owner
            event.entity?.id shouldBe case.id
            event.idempotencyKey shouldBe "agent.question:${q.id}"
            event.variables["sourceEventId"].asText() shouldBe q.id.toString()
            event.variables["agentName"].asText() shouldBe "Dev"
            event.variables["initiatorName"].asText() shouldBe "Dev"
            event.variables["question"].asText() shouldBe "Which branch?"
            event.variables["questionType"].asText() shouldBe "FREE_TEXT"
            event.variables["options"].values().map { it.asText() } shouldBe listOf("main", "dev")
            event.variables["caseTitle"].asText() shouldBe "Roadmap"
            event.variables["rootCaseId"].asText() shouldBe case.id.toString()
        }

        "a question addressed to a user notifies that user, not the owner" {
            val f = Fixture()
            val case = f.newCase()
            val addressee = UUID.randomUUID()

            f.notifier.onStored(question(case.id, userId = addressee), listOf(message(case.id)))

            f.events.single().recipientUserId shouldBe addressee
        }

        "an authorization question is not notified: its text is a URL with a state" {
            val f = Fixture()
            val case = f.newCase()

            f.notifier.onStored(
                question(
                    case.id,
                    text = "https://idp.example/authorize?state=secret",
                    type = QuestionType.OAUTH_AUTHORIZE,
                ),
                listOf(message(case.id)),
            )

            f.events shouldBe emptyList()
        }

        "the text of a question and its options are bounded" {
            val f = Fixture()
            val case = f.newCase()
            val options = (1..30).map { "o$it-" + "x".repeat(300) }

            f.notifier.onStored(question(case.id, text = "q".repeat(900), options = options), listOf(message(case.id)))

            val variables = f.events.single().variables
            variables["question"].asText().length shouldBe 500
            variables["options"].size() shouldBe 20
            variables["options"][0].asText().length shouldBe 200
        }

        "a question of a sub-case is notified with the root case" {
            val f = Fixture()
            val root = f.newCase("Root")
            val sub = f.newCase("Sub", parent = root)

            f.notifier.onStored(question(sub.id), listOf(message(sub.id)))

            val variables = f.events.single().variables
            variables["caseId"].asText() shouldBe sub.id.toString()
            variables["rootCaseId"].asText() shouldBe root.id.toString()
            variables["rootCaseTitle"].asText() shouldBe "Root"
        }

        // ----- confirmations ---------------------------------------------------------------------------------

        "a pending confirmation notifies the owner with a bounded preview of the input" {
            val f = Fixture()
            val case = f.newCase()
            val pending =
                PendingConfirmationEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    toolRequestId = "t1",
                    toolName = "FILES__remove",
                    inputJson = "x".repeat(400),
                )

            f.notifier.onStored(pending, listOf(message(case.id)))

            val event = f.events.single()
            event.typeId shouldBe NotificationIds.AGENT_CONFIRMATION_REQUIRED
            event.recipientUserId shouldBe owner
            event.idempotencyKey shouldBe "agent.confirmation_required:${pending.id}"
            event.variables["sourceEventId"].asText() shouldBe pending.id.toString()
            event.variables["toolName"].asText() shouldBe "FILES__remove"
            event.variables["inputPreview"].asText() shouldBe "x".repeat(160) + "\u2026"
        }

        // ----- end of turn -----------------------------------------------------------------------------------

        "two finishes in one turn share a key, a new message or an answer opens a new one" {
            val f = Fixture()
            val case = f.newCase()
            val first = message(case.id)

            f.notifier.onStored(finished(case.id), listOf(first))
            f.notifier.onStored(finished(case.id), listOf(first, finished(case.id)))
            val second = message(case.id)
            f.notifier.onStored(finished(case.id), listOf(first, finished(case.id), second))
            val answer =
                AnswerEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    questionId = UUID.randomUUID(),
                    actor = ownerActor,
                    answer = "yes",
                )
            f.notifier.onStored(finished(case.id), listOf(first, finished(case.id), second, answer))

            val keys = f.events.map { it.idempotencyKey }
            keys[0] shouldBe keys[1]
            keys[0] shouldBe "agent.finished:${case.id}:${first.id}"
            keys[2] shouldBe "agent.finished:${case.id}:${second.id}"
            keys[3] shouldBe "agent.finished:${case.id}:${answer.id}"
            f.events.all { it.typeId == NotificationIds.AGENT_FINISHED && it.recipientUserId == owner } shouldBe true
        }

        "the end of a turn of a sub-case is not notified" {
            val f = Fixture()
            val root = f.newCase()
            val sub = f.newCase("Sub", parent = root)

            f.notifier.onStored(finished(sub.id), listOf(message(sub.id)))
            f.notifier.onStored(
                ErrorEvent(namespaceId = namespaceId, caseId = sub.id, message = "boom"),
                listOf(message(sub.id)),
            )

            f.events shouldBe emptyList()
        }

        "an error notifies the owner and carries no error text" {
            val f = Fixture()
            val case = f.newCase()
            val start = message(case.id)
            val running =
                AgentRunningEvent(namespaceId = namespaceId, caseId = case.id, agentId = agentId, agentName = "Dev")

            f.notifier.onStored(
                ErrorEvent(namespaceId = namespaceId, caseId = case.id, message = "token sk-secret-123 rejected"),
                listOf(start, running),
            )

            val event = f.events.single()
            event.typeId shouldBe NotificationIds.AGENT_ERROR
            event.recipientUserId shouldBe owner
            event.idempotencyKey shouldBe "agent.error:${case.id}:${start.id}"
            event.variables["agentName"].asText() shouldBe "Dev"
            event.variables.toString() shouldNotContain "sk-secret-123"
            event.variables.toString() shouldNotContain "rejected"
        }

        "nobody started a turn: nothing is published" {
            val f = Fixture()
            val case = f.newCase()

            f.notifier.onStored(finished(case.id), emptyList())
            f.notifier.onStored(question(case.id), listOf(message(case.id, startsAgentTurn = false)))

            f.events shouldBe emptyList()
        }

        // ----- resolution ------------------------------------------------------------------------------------

        "an answer closes the notification of its question" {
            val f = Fixture()
            val case = f.newCase()
            val q = question(case.id)
            val answer = q.createAnswer(ownerActor, "main")

            f.notifier.onStored(answer, listOf(message(case.id), q))

            f.resolved shouldBe listOf("agent.question:${q.id}")
        }

        "an answer of someone else does not close a question addressed to a user" {
            val f = Fixture()
            val case = f.newCase()
            val addressee = UUID.randomUUID()
            val q = question(case.id, userId = addressee)
            val bystander = Actor(UUID.randomUUID().toString(), "Bob", ActorRole.USER)

            f.notifier.onStored(q.createAnswer(bystander, "main"), listOf(message(case.id), q))
            f.resolved shouldBe emptyList()

            f.notifier.onStored(
                q.createAnswer(Actor(addressee.toString(), "Alice", ActorRole.USER), "main"),
                listOf(message(case.id), q),
            )
            f.resolved shouldBe listOf("agent.question:${q.id}")
        }

        "an answer to a question that is not in the conversation resolves nothing" {
            val f = Fixture()
            val case = f.newCase()
            val unknownQuestion = question(case.id)

            f.notifier.onStored(unknownQuestion.createAnswer(ownerActor, "main"), listOf(message(case.id)))

            f.resolved shouldBe emptyList()
        }

        "a resolved confirmation closes the notification of its pending event" {
            val f = Fixture()
            val case = f.newCase()
            val pendingId = UUID.randomUUID()

            f.notifier.onStored(
                ConfirmationResolvedEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    pendingEventId = pendingId,
                    confirmed = true,
                ),
                listOf(message(case.id)),
            )

            f.resolved shouldBe listOf("agent.confirmation_required:$pendingId")
        }

        // ----- robustness ------------------------------------------------------------------------------------

        "an event that is not handled makes no read at all" {
            val cases = mockk<CaseRepository>()
            val notifier = CaseEventNotifier({ error("unexpected") }, { error("unexpected") }, cases, ObjectMapper())
            val caseId = UUID.randomUUID()

            notifier.onStored(message(caseId), emptyList())
            notifier.onStored(
                ToolRequestEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    toolRequestId = "t",
                    toolName = "x",
                    args = null,
                ),
                emptyList(),
            )

            verify(exactly = 0) { cases.findByIds(any(), any()) }
        }

        "a failing publisher, resolver or repository is swallowed" {
            val f = Fixture(failPublisher = true)
            val case = f.newCase()
            f.notifier.onStored(question(case.id), listOf(message(case.id)))

            val throwingCases =
                mockk<CaseRepository> { every { findByIds(any(), any()) } throws IllegalStateException("down") }
            val notifier = CaseEventNotifier({ error("down") }, { error("down") }, throwingCases, ObjectMapper())
            notifier.onStored(question(case.id), listOf(message(case.id)))
            notifier.onStored(question(case.id).createAnswer(ownerActor, "a"), listOf(message(case.id)))
            notifier.onStored(
                ConfirmationResolvedEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    pendingEventId = UUID.randomUUID(),
                    confirmed = false,
                ),
                emptyList(),
            )
        }

        "handles tells the six events apart from the others" {
            val caseId = UUID.randomUUID()
            val handled: List<CaseEvent> =
                listOf(
                    question(caseId),
                    finished(caseId),
                    ErrorEvent(namespaceId = namespaceId, caseId = caseId, message = "m"),
                    PendingConfirmationEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        toolRequestId = "t",
                        toolName = "n",
                        inputJson = "{}",
                    ),
                    AnswerEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        questionId = UUID.randomUUID(),
                        actor = ownerActor,
                        answer = "a",
                    ),
                    ConfirmationResolvedEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        pendingEventId = UUID.randomUUID(),
                        confirmed = true,
                    ),
                )

            handled.all { CaseEventNotifier.handles(it) } shouldBe true
            CaseEventNotifier.handles(message(caseId)) shouldBe false
        }
    })
