package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.Prompt
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * [CaseService.sendChatBridgeMessage] on a real [CaseServiceImpl] with in-memory repositories: the order of its checks, the
 * claim and its release, the anchor, and what Stop and Kill do when they land between the claim and the launch.
 */
class CaseServiceChatBridgeSendSpec :
    StringSpec({
        timeout = 15_000

        val namespaceId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val otherUserId: UUID = UUID.randomUUID()
        val agentName = "test-agent"
        val agentId: UUID = UUID.nameUUIDFromBytes(agentName.toByteArray())
        val userActor = Actor(id = userId.toString(), displayName = "Test User", role = ActorRole.USER)
        val activeUser = User(metadata = EntityMetadata(id = userId), externalId = "ext-1", email = "test@example.com")

        class TestGate : CaseLaunchGate {
            @Volatile var open = true

            override fun launchDecision(caseId: UUID): LaunchDecision = if (open) LaunchDecision.Admit else LaunchDecision.Wait("not ready")
        }

        class World(
            val gate: CaseLaunchGate? = null,
            val agent: Agent? = null,
            val prompts: () -> List<Prompt> = { emptyList() },
            val repository: CaseRepository = InMemoryCaseRepository(),
            val events: CaseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
            val coroutineContext: kotlin.coroutines.CoroutineContext = kotlinx.coroutines.Dispatchers.IO,
        ) {
            val runs = AtomicInteger()
            private val finishing: Agent =
                mockk {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "p"
                    every { llmModel } returns "m"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        runs.incrementAndGet()
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow { emit(AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName)) }
                    }
                }
            private val promptService: PromptService = mockk { every { findEffective(any(), any()) } answers { prompts() } }
            val service =
                CaseServiceImpl(
                    agentService =
                        mockk<AgentService> {
                            every { resolveAgentName(any(), any(), any()) } returns agentName
                            coEvery { findAgentByName(agentName, any(), any()) } returns (agent ?: finishing)
                        },
                    agentConfigService =
                        mockk<AgentConfigService> {
                            every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers {
                                listOf(AgentConfig(namespaceId = firstArg(), name = thirdArg<String?>() ?: agentName))
                            }
                        },
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = repository,
                    caseEventService = events,
                    userService =
                        mockk<UserService> {
                            every { findById(userId) } returns activeUser
                            every { getById(userId) } returns activeUser
                        },
                    namespaceService =
                        mockk<NamespaceService> {
                            every { findById(namespaceId) } returns Namespace(metadata = EntityMetadata(id = namespaceId), name = "ns", defaultAgentName = agentName)
                            every { resolveRunCostThreshold(any()) } returns null
                        },
                    caseConfig = CaseConfigProperties(),
                    permissionService = mockk<PermissionService>(relaxed = true),
                    promptService = promptService,
                    caseNamingService = mockk(relaxed = true),
                    limitsConfig = LimitsConfigProperties(),
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseLaunchGate = gate,
                    coroutineContext = coroutineContext,
                )

            fun newCase(): Case = service.create(Case(namespaceId = namespaceId))

            fun send(
                caseId: UUID,
                text: String = "hello",
                eventId: UUID = UUID.randomUUID(),
                actor: Actor = userActor,
            ): ChatBridgeSendResult = service.sendChatBridgeMessage(caseId, actor, listOf(MessageContent.Text(text)), eventId)

            fun status(caseId: UUID): CaseStatus = service.getById(caseId).status

            /** The conversation, without the status events the claim and its release persist. */
            fun logged(caseId: UUID): List<CaseEvent> = events.findByParent(caseId).filter { it !is CaseStatusEvent }

            fun userMessages(caseId: UUID): List<MessageEvent> = logged(caseId).filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.USER }

            fun awaitStatus(
                caseId: UUID,
                wanted: CaseStatus,
            ) = runBlocking { withTimeout(8_000) { while (status(caseId) != wanted) delay(10) } }
        }

        fun user(caseId: UUID, text: String = "first") =
            MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = userActor, content = listOf(MessageContent.Text(text)))

        fun question(
            caseId: UUID,
            type: QuestionType = QuestionType.FREE_TEXT,
            to: UUID? = null,
        ) = QuestionEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            agentId = agentId,
            agentName = agentName,
            question = "Which room?",
            questionType = type,
            options = if (type == QuestionType.FREE_TEXT) null else listOf("A", "B"),
            userId = to,
        )

        /** Puts [events] in the log of the case, live and stored, as a turn that already happened would have left them. */
        fun World.seed(
            caseId: UUID,
            vararg seeded: CaseEvent,
        ) {
            val runtime = service.getCaseRuntime(caseId)
            seeded.forEach { events.create(it) }
            runtime.pushEvents(seeded.toList())
        }

        "a message to an idle case is accepted, and its anchor is the stored message with the id given" {
            val w = World()
            val case = w.newCase()
            val eventId = UUID.randomUUID()

            val result = w.send(case.id, "hello", eventId)

            result shouldBe ChatBridgeSendResult.Accepted(eventId)
            w.awaitStatus(case.id, CaseStatus.IDLE)
            w.userMessages(case.id).map { it.id } shouldBe listOf(eventId)
            w.runs.get() shouldBe 1
        }

        "a second message continues the same case with one more turn and its own anchor" {
            val w = World()
            val case = w.newCase()
            val first = UUID.randomUUID()
            val second = UUID.randomUUID()

            w.send(case.id, "one", first)
            w.awaitStatus(case.id, CaseStatus.IDLE)
            val result = w.send(case.id, "two", second)
            w.awaitStatus(case.id, CaseStatus.IDLE)

            result shouldBe ChatBridgeSendResult.Accepted(second)
            w.userMessages(case.id).map { it.id } shouldBe listOf(first, second)
            w.runs.get() shouldBe 2
        }

        "with a prompt alias that expands to several messages, the given id is on the first stored message and is the anchor" {
            val w =
                World(
                    prompts = { listOf(Prompt(metadata = EntityMetadata(), name = "multi", content = listOf("step-1", "step-2", "step-3"))) },
                )
            val case = w.newCase()
            val eventId = UUID.randomUUID()

            val result = w.send(case.id, "/multi", eventId)
            w.awaitStatus(case.id, CaseStatus.IDLE)
            runBlocking { withTimeout(8_000) { while (w.runs.get() < 3) delay(10) } }
            w.awaitStatus(case.id, CaseStatus.IDLE)

            result shouldBe ChatBridgeSendResult.Accepted(eventId)
            val stored = w.userMessages(case.id)
            stored.size shouldBe 3
            stored.first().id shouldBe eventId
            stored.first().content shouldBe listOf(MessageContent.Text("step-1"))
            stored.drop(1).none { it.id == eventId } shouldBe true
        }

        "a message that is a replay finds its own event, in ANY case, and adds nothing and claims nothing" {
            val w = World()
            val first = w.newCase()
            val other = w.newCase()
            val eventId = UUID.randomUUID()
            w.send(first.id, "hello", eventId)
            w.awaitStatus(first.id, CaseStatus.IDLE)
            val before = w.logged(other.id).size

            val result = w.send(other.id, "hello again", eventId)

            result shouldBe ChatBridgeSendResult.Duplicate(first.id, eventId)
            w.logged(first.id).count { it.id == eventId } shouldBe 1
            w.logged(other.id).size shouldBe before
            w.status(other.id) shouldBe CaseStatus.CREATED
            w.runs.get() shouldBe 1
        }

        "the duplicate check comes before the state checks: a replay answers Duplicate even for a stuck case" {
            val w = World()
            val case = w.newCase()
            val eventId = UUID.randomUUID()
            w.send(case.id, "hello", eventId)
            w.awaitStatus(case.id, CaseStatus.IDLE)
            val restarted = World(repository = w.repository, events = w.events)
            w.repository.save(w.service.getById(case.id).copy(status = CaseStatus.RUNNING))

            restarted.send(case.id, "hello", eventId) shouldBe ChatBridgeSendResult.Duplicate(case.id, eventId)
        }

        "a case that is running is Busy, and nothing is added" {
            val started = CompletableDeferred<Unit>()
            val hanging: Agent =
                mockk {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "p"
                    every { llmModel } returns "m"
                    every { run(any<List<CaseEvent>>(), any()) } returns
                        flow {
                            started.complete(Unit)
                            awaitCancellation()
                        }
                }
            val w = World(agent = hanging)
            val case = w.newCase()
            w.send(case.id, "long job")
            runBlocking { withTimeout(8_000) { started.await() } }
            val before = w.logged(case.id).size

            val result = w.send(case.id, "impatient")

            result shouldBe ChatBridgeSendResult.Busy
            w.logged(case.id).size shouldBe before
            w.userMessages(case.id).size shouldBe 1
            w.service.killCase(case.id)
        }

        "a case whose turn is held by the launch gate is Busy too, and nothing is added" {
            val gate = TestGate().apply { open = false }
            val w = World(gate = gate)
            val case = w.newCase()
            w.send(case.id, "first").shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
            w.status(case.id) shouldBe CaseStatus.PENDING
            val before = w.logged(case.id).size

            val result = w.send(case.id, "second")

            result shouldBe ChatBridgeSendResult.Busy
            w.logged(case.id).size shouldBe before
        }

        "a case persisted as RUNNING with no live runtime is Stuck, and nothing is added or changed" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.RUNNING))
            val restarted = World(repository = w.repository, events = w.events)

            val result = restarted.send(case.id)

            result shouldBe ChatBridgeSendResult.Stuck
            restarted.logged(case.id).size shouldBe 0
            restarted.status(case.id) shouldBe CaseStatus.RUNNING
            restarted.service.findActiveRuntime(case.id) shouldBe null
        }

        "a case persisted as PENDING with no live runtime is Stuck too" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.PENDING))
            val restarted = World(repository = w.repository, events = w.events)

            restarted.send(case.id) shouldBe ChatBridgeSendResult.Stuck
        }

        "a runtime this process launched is Busy, not Stuck, in the instant between the launch and the start of run(): nothing is added" {
            // A launcher that has not started run() yet: the launched coroutine stays queued on a dispatcher nobody advances.
            val paused = kotlinx.coroutines.test.StandardTestDispatcher()
            val w = World(coroutineContext = paused)
            val case = w.newCase()
            w.send(case.id, "first").shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
            w.service.findActiveRuntime(case.id)!!.isRunning() shouldBe false
            w.service.findActiveRuntime(case.id)!!.statusFlow.value shouldBe CaseStatus.PENDING
            val before = w.logged(case.id).size

            val result = w.send(case.id, "second")

            result shouldBe ChatBridgeSendResult.Busy
            w.logged(case.id).size shouldBe before
            w.userMessages(case.id).size shouldBe 1
        }

        "a runtime rehydrated into RUNNING, that nothing of this process runs, is Stuck, and is not claimed" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.RUNNING))
            val restarted = World(repository = w.repository, events = w.events)
            val rehydrated = restarted.service.getCaseRuntime(case.id)
            rehydrated.rehydratedInFlight shouldBe true
            rehydrated.statusFlow.value shouldBe CaseStatus.RUNNING

            val result = restarted.send(case.id)

            result shouldBe ChatBridgeSendResult.Stuck
            restarted.logged(case.id).size shouldBe 0
            restarted.status(case.id) shouldBe CaseStatus.RUNNING
            rehydrated.rehydratedInFlight shouldBe true
        }

        "a runtime rehydrated into PENDING is Stuck too, unless a launch gate holds that very turn" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.PENDING))
            val restarted = World(repository = w.repository, events = w.events)
            restarted.service.getCaseRuntime(case.id)

            restarted.send(case.id) shouldBe ChatBridgeSendResult.Stuck
        }

        "a web message into a stranded case that fails to be stored leaves it Stuck for the bridge, a stored one makes it Busy" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.RUNNING))
            val failing = World(repository = w.repository, events = w.events, prompts = { error("prompt store down") })
            failing.service.getCaseRuntime(case.id)

            io.kotest.assertions.throwables.shouldThrow<IllegalStateException> {
                failing.service.addMessage(case.id, userActor, listOf(MessageContent.Text("/anything")))
            }

            failing.send(case.id) shouldBe ChatBridgeSendResult.Stuck

            val healthy = World(repository = w.repository, events = w.events, coroutineContext = kotlinx.coroutines.test.StandardTestDispatcher())
            healthy.service.getCaseRuntime(case.id).rehydratedInFlight shouldBe true
            healthy.service.addMessage(case.id, userActor, listOf(MessageContent.Text("from the web")))
            healthy.service.getCaseRuntime(case.id).rehydratedInFlight shouldBe false
            healthy.send(case.id) shouldBe ChatBridgeSendResult.Busy
        }

        "a runtime built for a new or an idle case was never in flight: it is not rehydratedInFlight" {
            val w = World()
            val fresh = w.newCase()
            w.service.getCaseRuntime(fresh.id).rehydratedInFlight shouldBe false
            val idle = w.repository.save(w.newCase().copy(status = CaseStatus.IDLE))
            World(repository = w.repository, events = w.events).service.getCaseRuntime(idle.id).rehydratedInFlight shouldBe false
        }

        "claiming a rehydrated runtime makes its status real again: the next message to it is Busy, not Stuck" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.IDLE))
            val restarted = World(repository = w.repository, events = w.events, coroutineContext = kotlinx.coroutines.test.StandardTestDispatcher())
            restarted.send(case.id).shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()

            restarted.send(case.id) shouldBe ChatBridgeSendResult.Busy
        }

        "a terminal case is refused, and a missing one too" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.KILLED))
            val removed = w.newCase()
            w.service.delete(removed.id)

            w.send(case.id).shouldBeInstanceOf<ChatBridgeSendResult.Refused>()
            w.send(removed.id).shouldBeInstanceOf<ChatBridgeSendResult.Refused>()
            w.send(UUID.randomUUID()).shouldBeInstanceOf<ChatBridgeSendResult.Refused>()
            w.userMessages(case.id).size shouldBe 0
        }

        "right after a reopen, with no runtime yet, the message is accepted: the runtime is rehydrated" {
            val w = World()
            val case = w.newCase()
            w.repository.save(case.copy(status = CaseStatus.ERROR))
            val restarted = World(repository = w.repository, events = w.events)

            restarted.service.reopenCase(case.id)
            restarted.service.findActiveRuntime(case.id) shouldBe null
            val eventId = UUID.randomUUID()
            val result = restarted.send(case.id, "back again", eventId)

            result shouldBe ChatBridgeSendResult.Accepted(eventId)
            restarted.awaitStatus(case.id, CaseStatus.IDLE)
            restarted.runs.get() shouldBe 1
        }

        "an unresolved confirmation, anywhere in the log, blocks: nothing is added and the claim is released" {
            val w = World()
            val case = w.newCase()
            w.seed(
                case.id,
                user(case.id),
                PendingConfirmationEvent(namespaceId = namespaceId, caseId = case.id, toolRequestId = "c1", toolName = "FILES__remove", inputJson = "{}"),
            )
            val before = w.logged(case.id).size

            val result = w.send(case.id)

            result shouldBe ChatBridgeSendResult.Blocked(TurnGuard.Reason.CONFIRMATION, null)
            w.logged(case.id).size shouldBe before
            w.status(case.id) shouldBe CaseStatus.IDLE
            w.service.getCaseRuntime(case.id).statusFlow.value shouldBe CaseStatus.IDLE
            w.runs.get() shouldBe 0
        }

        "a resolved confirmation does not block" {
            val w = World()
            val case = w.newCase()
            val pending = PendingConfirmationEvent(namespaceId = namespaceId, caseId = case.id, toolRequestId = "c1", toolName = "T", inputJson = "{}")
            w.seed(case.id, user(case.id), pending, ConfirmationResolvedEvent(namespaceId = namespaceId, caseId = case.id, pendingEventId = pending.id, confirmed = true))

            w.send(case.id).shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
        }

        "a choice question and an OAuth question block, and a free-text question of another user blocks" {
            listOf(
                Triple(QuestionType.SINGLE_CHOICE, null as UUID?, TurnGuard.Reason.CHOICE),
                Triple(QuestionType.OPEN_CHOICE, null, TurnGuard.Reason.CHOICE),
                Triple(QuestionType.OAUTH_AUTHORIZE, null, TurnGuard.Reason.OAUTH),
                Triple(QuestionType.FREE_TEXT, otherUserId, TurnGuard.Reason.OTHER_USER),
            ).forEach { (type, to, reason) ->
                val w = World()
                val case = w.newCase()
                w.seed(case.id, user(case.id), question(case.id, type, to))
                val before = w.logged(case.id).size

                val result = w.send(case.id)

                result.shouldBeInstanceOf<ChatBridgeSendResult.Blocked>().reason shouldBe reason
                w.logged(case.id).size shouldBe before
                w.status(case.id) shouldBe CaseStatus.IDLE
                w.runs.get() shouldBe 0
            }
        }

        "a blocked result carries the name of the agent that asked, so that the chat can say who is waiting" {
            val w = World()
            val case = w.newCase()
            val asked = question(case.id, QuestionType.SINGLE_CHOICE).copy(agentName = "Planner")
            w.seed(case.id, user(case.id), asked)

            w.send(case.id) shouldBe ChatBridgeSendResult.Blocked(TurnGuard.Reason.CHOICE, "Which room?\n\n- A\n- B", "Planner")
        }

        "the name of a blocked confirmation is the author of the agent message that words it, and none without wording" {
            val worded = World()
            val a = worded.newCase()
            val author = Actor(id = UUID.randomUUID().toString(), displayName = "Reporter", role = ActorRole.AGENT)
            worded.seed(
                a.id,
                user(a.id),
                PendingConfirmationEvent(namespaceId = namespaceId, caseId = a.id, toolRequestId = "c1", toolName = "T", inputJson = "{}"),
                MessageEvent(namespaceId = namespaceId, caseId = a.id, actor = author, content = listOf(MessageContent.Text("Delete report.md?"))),
            )
            worded.send(a.id) shouldBe ChatBridgeSendResult.Blocked(TurnGuard.Reason.CONFIRMATION, "Delete report.md?", "Reporter")

            val bare = World()
            val b = bare.newCase()
            bare.seed(b.id, user(b.id), PendingConfirmationEvent(namespaceId = namespaceId, caseId = b.id, toolRequestId = "c1", toolName = "T", inputJson = "{}"))
            bare.send(b.id) shouldBe ChatBridgeSendResult.Blocked(TurnGuard.Reason.CONFIRMATION, null, null)
        }

        "an unanswered free-text question for this user, or for nobody, receives the message as its answer, with the id given" {
            listOf(userId, null).forEach { to ->
                val w = World()
                val case = w.newCase()
                val q = question(case.id, to = to)
                w.seed(case.id, user(case.id), q)
                val eventId = UUID.randomUUID()

                val result = w.send(case.id, "Room A", eventId)

                result shouldBe ChatBridgeSendResult.Accepted(eventId)
                val answer = w.logged(case.id).filterIsInstance<AnswerEvent>().single()
                answer.id shouldBe eventId
                answer.questionId shouldBe q.id
                answer.answer shouldBe "Room A"
                w.userMessages(case.id).size shouldBe 1
                w.awaitStatus(case.id, CaseStatus.IDLE)
                w.runs.get() shouldBe 1
            }
        }

        "a question already answered on the web is no obstacle: the message starts a new turn" {
            val w = World()
            val case = w.newCase()
            val q = question(case.id)
            w.seed(case.id, user(case.id), q, q.createAnswer(userActor, "Room B"), AgentFinishedEvent(namespaceId = namespaceId, caseId = case.id, agentId = agentId, agentName = agentName))

            val result = w.send(case.id, "next")

            result.shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
            w.logged(case.id).filterIsInstance<AnswerEvent>().size shouldBe 1
        }

        "an exception after the claim releases it, adds nothing and is rethrown" {
            val w = World(prompts = { error("prompt store down") })
            val case = w.newCase()

            shouldThrow<IllegalStateException> { w.send(case.id, "/anything") }

            w.userMessages(case.id).size shouldBe 0
            w.status(case.id) shouldBe CaseStatus.IDLE
            w.service.getCaseRuntime(case.id).statusFlow.value shouldBe CaseStatus.IDLE
            w.send(case.id, "plain").shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
        }

        // Stop and Kill land between the claim and the launch: the prompt lookup runs exactly there.

        "WITHOUT a launch gate, a Stop between the claim and the launch is lost: the launch resets it and the turn runs (same as a web message)" {
            lateinit var w: World
            lateinit var caseId: UUID
            var landed = false
            w = World(prompts = { if (!landed) { landed = true; w.service.interruptCase(caseId) }; emptyList() })
            caseId = w.newCase().id

            val result = w.send(caseId, "/go")
            w.awaitStatus(caseId, CaseStatus.IDLE)

            result.shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
            landed shouldBe true
            w.runs.get() shouldBe 1
        }

        "WITHOUT a launch gate, a Kill between the claim and the launch is not honoured as KILLED: the turn is launched on an evicted runtime (same gap as a web message)" {
            lateinit var w: World
            lateinit var caseId: UUID
            var landed = false
            w = World(prompts = { if (!landed) { landed = true; w.service.killCase(caseId) }; emptyList() })
            caseId = w.newCase().id

            val result = w.send(caseId, "/go")
            runBlocking { delay(500) }

            result.shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
            landed shouldBe true
            // Pinned, not wished: the message was stored and the case does not stay KILLED.
            w.status(caseId) shouldBe CaseStatus.ERROR
        }

        "WITH a launch gate, a Kill between the claim and the launch is honoured: nothing runs and the case stays KILLED" {
            lateinit var w: World
            lateinit var caseId: UUID
            var landed = false
            w = World(gate = TestGate(), prompts = { if (!landed) { landed = true; w.service.killCase(caseId) }; emptyList() })
            caseId = w.newCase().id

            w.send(caseId, "/go")
            runBlocking { delay(500) }

            landed shouldBe true
            w.runs.get() shouldBe 0
            w.status(caseId) shouldBe CaseStatus.KILLED
        }

        "WITH a launch gate, a Stop between the claim and the launch is lost as well: the turn is claimed again and runs" {
            lateinit var w: World
            lateinit var caseId: UUID
            var landed = false
            w = World(gate = TestGate(), prompts = { if (!landed) { landed = true; w.service.interruptCase(caseId) }; emptyList() })
            caseId = w.newCase().id

            val result = w.send(caseId, "/go")
            w.awaitStatus(caseId, CaseStatus.IDLE)
            runBlocking { delay(300) }

            result.shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
            landed shouldBe true
            w.runs.get() shouldBe 1
        }

        "a gated case whose workspace refuses new input is Refused, and nothing is claimed" {
            val refusing =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID) = LaunchDecision.Admit

                    override fun requireAccepting(caseId: UUID) = throw io.whozoss.agentos.exception.ConflictException("workspace is being removed")
                }
            val w = World(gate = refusing)
            val case = w.newCase()

            val result = w.send(case.id)

            result shouldBe ChatBridgeSendResult.Refused("workspace is being removed")
            w.status(case.id) shouldBe CaseStatus.CREATED
            w.logged(case.id).size shouldBe 0
        }

        "the claims of concurrent messages to one idle case: exactly one is accepted, the others are Busy, none is Stuck" {
            val threadCount = 8
            // All threads meet INSIDE the gate check, which runs just before the claim, and are released together: the claim
            // is then really contended. A non-atomic claim lets several of them through.
            val meeting = java.util.concurrent.CyclicBarrier(threadCount)
            val metTogether = AtomicInteger()
            val gate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision = LaunchDecision.Wait("held")

                    override fun requireAccepting(caseId: UUID) {
                        meeting.await(10, TimeUnit.SECONDS)
                        metTogether.incrementAndGet()
                    }
                }
            val w = World(gate = gate)
            val case = w.newCase()
            val results = CopyOnWriteArrayList<ChatBridgeSendResult>()
            val startGate = java.util.concurrent.CountDownLatch(1)
            val ready = java.util.concurrent.CountDownLatch(threadCount)

            val threads =
                (1..threadCount).map {
                    Thread {
                        ready.countDown()
                        startGate.await()
                        results += w.send(case.id, "m$it")
                    }
                }
            threads.forEach(Thread::start)
            ready.await()
            startGate.countDown()
            threads.forEach(Thread::join)

            metTogether.get() shouldBe threadCount
            results.map { it::class.simpleName }.groupingBy { it }.eachCount() shouldBe mapOf("Accepted" to 1, "Busy" to threadCount - 1)
            w.userMessages(case.id).size shouldBe 1
        }

        "the guard scans the log AFTER the claim: the case is already PENDING, in memory and persisted, and a block gives IDLE back" {
            val w = World()
            val case = w.newCase()
            w.seed(
                case.id,
                user(case.id),
                PendingConfirmationEvent(namespaceId = namespaceId, caseId = case.id, toolRequestId = "c1", toolName = "T", inputJson = "{}"),
            )
            val seenInMemory = CopyOnWriteArrayList<CaseStatus>()
            val seenPersisted = CopyOnWriteArrayList<CaseStatus>()
            io.mockk.mockkObject(TurnGuard)
            try {
                every { TurnGuard.check(any(), any()) } answers {
                    seenInMemory += w.service.findActiveRuntime(case.id)!!.statusFlow.value
                    seenPersisted += w.status(case.id)
                    callOriginal()
                }

                val result = w.send(case.id)

                result.shouldBeInstanceOf<ChatBridgeSendResult.Blocked>()
            } finally {
                io.mockk.unmockkObject(TurnGuard)
            }

            seenInMemory shouldBe listOf(CaseStatus.PENDING)
            seenPersisted shouldBe listOf(CaseStatus.PENDING)
            w.service.findActiveRuntime(case.id)!!.statusFlow.value shouldBe CaseStatus.IDLE
            w.status(case.id) shouldBe CaseStatus.IDLE
        }

        "a message that is not blocked is stored only after the claim too: the stored message sees a PENDING case" {
            val w = World()
            val case = w.newCase()
            val seen = CopyOnWriteArrayList<CaseStatus>()
            io.mockk.mockkObject(TurnGuard)
            try {
                every { TurnGuard.check(any(), any()) } answers {
                    seen += w.service.findActiveRuntime(case.id)!!.statusFlow.value
                    callOriginal()
                }

                w.send(case.id).shouldBeInstanceOf<ChatBridgeSendResult.Accepted>()
            } finally {
                io.mockk.unmockkObject(TurnGuard)
            }

            seen shouldBe listOf(CaseStatus.PENDING)
        }
    })
