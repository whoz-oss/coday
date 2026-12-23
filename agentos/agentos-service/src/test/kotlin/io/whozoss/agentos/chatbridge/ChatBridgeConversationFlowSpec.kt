package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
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
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.caseFlow.CaseLaunchGate
import io.whozoss.agentos.caseFlow.CaseServiceImpl
import io.whozoss.agentos.caseFlow.InMemoryCaseRepository
import io.whozoss.agentos.caseFlow.LaunchDecision
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.RunCostService
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The chat bridge processor over a real [CaseServiceImpl] (in-memory repositories, a scripted agent), with and without a
 * launch gate: what the mock-based unit spec cannot show, namely the claim protocol against the real runtime.
 */
class ChatBridgeConversationFlowSpec :
    StringSpec({
        timeout = 30_000

        val namespaceId = UUID.randomUUID()
        val agentName = "Astra"
        val agentId = UUID.nameUUIDFromBytes(agentName.toByteArray())
        val jane = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "jane-ext", email = "jane@acme.com", firstname = "Jane", lastname = "Doe")
        val texts = ChatBridgeTexts(product = "Whoz", assistant = "Astra")

        class Gate : CaseLaunchGate {
            @Volatile var open = true

            @Volatile var refuse: RuntimeException? = null

            override fun launchDecision(caseId: UUID) = if (open) LaunchDecision.Admit else LaunchDecision.Wait("held")

            override fun requireAccepting(caseId: UUID) {
                refuse?.let { throw it }
            }
        }

        class World(
            gated: Boolean,
            graceMs: Long = 5_000,
        ) {
            val gate = if (gated) Gate() else null
            val runs = AtomicInteger()

            /** Suspends the next turns of the agent until completed. */
            @Volatile var hold: CompletableDeferred<Unit>? = null

            /** What the agent writes for one run, given the log it was started with. */
            @Volatile var script: (UUID, List<CaseEvent>) -> List<CaseEvent> = { caseId, _ -> listOf(said(caseId, "reply ${runs.get()}"), finished(caseId)) }

            fun said(caseId: UUID, text: String) =
                MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = Actor(agentId.toString(), agentName, ActorRole.AGENT), content = listOf(MessageContent.Text(text)))

            fun finished(caseId: UUID) = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName)

            fun asked(caseId: UUID, type: QuestionType = QuestionType.FREE_TEXT) =
                QuestionEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName, question = "Which room?", questionType = type)

            private val agent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "p"
                    every { llmModel } returns "m"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val events = firstArg<List<CaseEvent>>()
                        flow {
                            runs.incrementAndGet()
                            hold?.await()
                            script(events.first().caseId, events).forEach { emit(it) }
                        }
                    }
                }
            private val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns agent
                }
            val cases = InMemoryCaseRepository()
            val events: CaseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            private val users = mockk<UserService> {
                every { findById(jane.id) } returns jane
                every { getById(jane.id) } returns jane
                every { findActiveByEmail(any()) } returns listOf(jane)
            }
            private val namespace = Namespace(metadata = EntityMetadata(id = namespaceId), name = "Acme", externalId = "acme-42", defaultAgentName = agentName)
            private val permissions = mockk<PermissionService>(relaxed = true) { every { hasPermission(any(), any(), any(), any()) } returns true }
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = mockk<AgentConfigService> {
                        every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers { listOf(AgentConfig(namespaceId = firstArg(), name = thirdArg<String?>() ?: agentName)) }
                    },
                    agentConfigProperties = AgentConfigProperties(agentName = null),
                    caseRepository = cases,
                    caseEventService = events,
                    userService = users,
                    namespaceService = mockk<NamespaceService> {
                        every { findById(namespaceId) } returns namespace
                        every { resolveRunCostThreshold(any()) } returns null
                        every { findByExternalId("acme-42") } returns namespace
                    },
                    caseConfig = CaseConfigProperties(idleEvictionGraceMs = graceMs),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissions,
                    promptService = mockk<PromptService>(relaxed = true),
                    caseNamingService = mockk(relaxed = true),
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseLaunchGate = gate,
                )
            val posted = CopyOnWriteArrayList<AnswerCallback>()
            val nodes = ConcurrentHashMap<String, ChatBridgeConversation>()
            private val properties = ChatBridgeProperties(enabled = true, inboundToken = "t", signingSecret = "s", answerUrl = "https://b.example.com/a", watchTimeoutSeconds = 10)
            val processor =
                ChatBridgeEventProcessor(
                    userService = users,
                    permissionService = permissions,
                    namespaceService = mockk<NamespaceService> { every { findByExternalId("acme-42") } returns namespace },
                    agentService = agentService,
                    agentConfigProperties = AgentConfigProperties(agentName = null),
                    userSessionContextResolver = UserSessionContextResolver(null),
                    turns =
                        ChatBridgeTurnService(
                            caseService = service,
                            caseEventService = events,
                            conversations =
                                mockk {
                                    every { findById(any<String>()) } answers { Optional.ofNullable(nodes[firstArg()]) }
                                    every { save(any<ChatBridgeConversation>()) } answers { firstArg<ChatBridgeConversation>().also { nodes[it.id] = it } }
                                },
                            runCostService = mockk<RunCostService> { every { isPaused(any()) } returns false },
                            permissionService = permissions,
                            properties = properties,
                        ),
                    answerClient = { posted += it },
                    properties = properties,
                    cacheManager = ChatBridgeCacheConfiguration.cacheManagerOf(properties, java.time.Clock.systemUTC()),
                )

            fun message(id: String, text: String = "hello"): ChatBridgeEvent =
                ChatBridgeEvent(
                    eventId = id,
                    type = ChatBridgeEvent.EventType.MESSAGE,
                    identity = ChatBridgeEvent.Identity("jane@acme.com"),
                    input = ChatBridgeEvent.Input(ChatBridgeEvent.InputType.TEXT, text),
                    tenant = ChatBridgeEvent.Tenant("acme-42"),
                    conversation = ChatBridgeEvent.Conversation(channel = "slack", conversationId = "C1", threadId = "t1"),
                )

            fun say(id: String, text: String = "hello"): String {
                runBlocking { processor.process(message(id, text)) }
                return posted.single { it.eventId == id }.answers.single().markdown
            }

            val caseId: UUID get() = cases.findByParent(namespaceId).single().id

            fun userMessages() = events.findByParent(caseId).filterIsInstance<MessageEvent>().count { it.actor.role == ActorRole.USER }

            suspend fun until(condition: () -> Boolean) = withTimeout(8_000) { while (!condition()) delay(10) }
        }

        listOf(false, true).forEach { gated ->
            val mode = if (gated) "with a launch gate" else "without a launch gate"

            "$mode: a conversation continues its case, each message getting its own reply" {
                val w = World(gated)

                w.say("e1") shouldBe "[Astra] reply 1"
                w.say("e2") shouldBe "[Astra] reply 2"
                w.say("e3") shouldBe "[Astra] reply 3"

                w.cases.findByParent(namespaceId).size shouldBe 1
                w.userMessages() shouldBe 3
                w.runs.get() shouldBe 3
                w.service.shutdown()
            }

            "$mode: eight messages at once while a turn runs are one accepted and seven busy" {
                val w = World(gated)
                w.say("first")
                w.hold = CompletableDeferred()

                val answers =
                    runBlocking {
                        val tasks = (1..8).map { async(Dispatchers.Default) { w.processor.process(w.message("m$it")) } }
                        w.until { w.posted.count { it.eventId.startsWith("m") } == 7 }
                        w.hold!!.complete(Unit)
                        tasks.awaitAll()
                        w.posted.filter { it.eventId.startsWith("m") }.map { it.answers.single().markdown }
                    }

                answers.count { it == texts.busy } shouldBe 7
                answers.count { it == "[Astra] reply 2" } shouldBe 1
                w.userMessages() shouldBe 2
                w.runs.get() shouldBe 2
                w.service.shutdown()
            }

            "$mode: a free-text question is answered by the next message, which resumes the agent, and the reply is that turn's" {
                val w = World(gated)
                w.script = { caseId, log ->
                    if (log.any { it is AnswerEvent }) listOf(w.said(caseId, "Booked Room A"), w.finished(caseId)) else listOf(w.finished(caseId), w.asked(caseId))
                }

                w.say("e1", "book a room") shouldBe "[Astra] Which room?\n\n${texts.continueOnWeb}"
                w.say("e2", "Room A") shouldBe "[Astra] Booked Room A"

                val log = w.events.findByParent(w.caseId)
                log.filterIsInstance<AnswerEvent>().single().answer shouldBe "Room A"
                w.userMessages() shouldBe 1
                w.service.shutdown()
            }

            "$mode: a choice question that nobody answered blocks the next message, which is not sent" {
                val w = World(gated)
                w.script = { caseId, _ -> listOf(w.finished(caseId), w.asked(caseId, QuestionType.SINGLE_CHOICE)) }

                w.say("e1") shouldBe "[Astra] Which room?\n\n${texts.continueOnWeb}"
                w.say("e2", "whatever") shouldBe "[Astra] Which room?\n\n${texts.continueOnWeb}"

                w.userMessages() shouldBe 1
                w.runs.get() shouldBe 1
                w.service.findActiveRuntime(w.caseId)?.claimPending() shouldBe CaseStatus.PENDING
                w.service.shutdown()
            }

            // A5: observed behaviour, not a decision. The guard reads a question followed by agent text as stale.
            "$mode: a question followed by agent text in the same turn is not pending, so the next free-text message is a plain message" {
                val w = World(gated)
                w.script = { caseId, _ -> listOf(w.finished(caseId), w.asked(caseId), w.said(caseId, "Waiting for your pick.")) }

                w.say("e1") shouldBe "[Astra] Waiting for your pick."
                w.say("e2", "Room A")

                w.events.findByParent(w.caseId).filterIsInstance<AnswerEvent>().size shouldBe 0
                w.userMessages() shouldBe 2
                w.service.shutdown()
            }

            "$mode: a runtime evicted while the conversation is idle is rehydrated, and the conversation continues" {
                val w = World(gated, graceMs = 25)
                w.say("e1")
                runBlocking { w.until { w.service.findActiveRuntime(w.caseId) == null } }

                w.say("e2") shouldBe "[Astra] reply 2"

                w.cases.findByParent(namespaceId).size shouldBe 1
                w.service.shutdown()
            }

            "$mode: a killed case is reopened and the conversation continues" {
                val w = World(gated)
                w.say("e1")
                w.service.killCase(w.caseId)

                w.say("e2") shouldBe "[Astra] reply 2"

                w.cases.findByParent(namespaceId).size shouldBe 1
                w.service.shutdown()
            }

            "$mode: a case persisted RUNNING with no runtime is not continued: the text is posted, nothing is added, no runtime is made" {
                val w = World(gated, graceMs = 25)
                w.say("e1")
                runBlocking { w.until { w.service.findActiveRuntime(w.caseId) == null } }
                w.cases.save(w.cases.findByParent(namespaceId).single().copy(status = CaseStatus.RUNNING))

                w.say("e2") shouldBe texts.cannotContinue

                w.userMessages() shouldBe 1
                w.service.findActiveRuntime(w.caseId) shouldBe null
                w.service.shutdown()
            }
        }

        "a message refused by the case after the claim releases it: the error is posted and the next message goes through" {
            val w = World(gated = true)
            w.say("e1")
            w.gate!!.refuse = IllegalStateException("workspace removed")

            w.say("e2") shouldBe texts.error

            w.gate.refuse = null
            w.service.findActiveRuntime(w.caseId)!!.statusFlow.value shouldBe CaseStatus.IDLE
            w.cases.findByParent(namespaceId).single().status shouldBe CaseStatus.IDLE
            w.say("e3") shouldBe "[Astra] reply 2"
            w.service.shutdown()
        }

        "a turn held by the gate keeps the conversation busy, and is started, not dropped, once the gate opens" {
            val w = World(gated = true)
            w.say("e1")
            w.gate!!.open = false

            val held = CoroutineScope(Dispatchers.Default).async { w.processor.process(w.message("e2")) }
            runBlocking { w.until { w.cases.findByParent(namespaceId).single().status == CaseStatus.PENDING } }
            w.say("e3") shouldBe texts.busy
            w.runs.get() shouldBe 1
            w.gate.open = true
            w.service.resumeIfPending(w.caseId)
            runBlocking { held.await() }

            w.posted.single { it.eventId == "e2" }.answers.single().markdown shouldBe "[Astra] reply 2"
            w.runs.get() shouldBe 2
            w.service.shutdown()
        }

        // Negative control: the protocol without publishing the claim is the one the processor must not follow.
        "a claim that is not published makes the gate drop the held turn" {
            val w = World(gated = true)
            w.say("e1")
            w.gate!!.open = false
            val runtime = w.service.getCaseRuntime(w.caseId)
            runtime.claimPending() shouldBe CaseStatus.PENDING

            w.service.addMessage(w.caseId, Actor(jane.id.toString(), "Jane", ActorRole.USER), listOf(MessageContent.Text("again")))
            w.gate.open = true
            w.service.resumeIfPending(w.caseId)
            runBlocking { delay(500) }

            w.runs.get() shouldBe 1
            w.service.shutdown()
        }

        "a replay of the event whose turn still runs waits for that turn: it claims nothing, adds nothing, and gets the same reply" {
            val w = World(gated = false)
            w.say("e1")
            w.hold = CompletableDeferred()

            runBlocking {
                val first = async(Dispatchers.Default) { w.processor.process(w.message("m")) }
                w.until { w.nodes.values.single().lastEventId == "m" }
                val replay = async(Dispatchers.Default) { w.processor.process(w.message("m")) }
                delay(300)
                w.posted.count { it.eventId == "m" } shouldBe 0
                w.hold!!.complete(Unit)
                awaitAll(first, replay)
            }

            w.posted.filter { it.eventId == "m" }.map { it.answers.single().markdown } shouldBe listOf("[Astra] reply 2", "[Astra] reply 2")
            w.userMessages() shouldBe 2
            w.runs.get() shouldBe 2
            w.service.shutdown()
        }

        "two simultaneous first messages of one conversation start one case, over the real service" {
            val w = World(gated = false)

            runBlocking { listOf("a", "b").map { async(Dispatchers.Default) { w.processor.process(w.message(it)) } }.awaitAll() }

            w.cases.findByParent(namespaceId).size shouldBe 1
            w.posted.map { it.eventId }.toSet() shouldBe setOf("a", "b")
            w.service.shutdown()
        }
    })
