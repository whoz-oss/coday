package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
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
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseServiceImpl
import io.whozoss.agentos.caseFlow.InMemoryCaseRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.RunCostService
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The conversation of the chat bridge end to end on the REAL [CaseServiceImpl] (in-memory repositories, its real runtime and
 * run loop) and the REAL [ChatBridgeEventProcessor]. Only what is outside AgentOS is stubbed: the agent, whose turn answers
 * with the number of its turn, and the answer client, which records. What it proves, that the unit specs cannot: the second
 * message of a conversation finds the case the first one created, runs exactly one more turn in it, and is answered with the
 * reply of that turn; a replay stores nothing and posts the logged reply; a turn lost with its process is answered at once.
 *
 * The persistent lookup by key, creator and ADMIN is the repository's: the in-memory one answers it from the key and the
 * creator, the ADMIN rule is covered against Neo4j in `EmbeddedNeo4jCaseExternalThreadSpec`.
 */
class ChatBridgeConversationFlowSpec :
    StringSpec({
        timeout = 30_000

        val namespaceId: UUID = UUID.randomUUID()
        val namespace = Namespace(metadata = EntityMetadata(id = namespaceId), name = "Acme", externalId = "acme-42", defaultAgentName = "Astra")
        val jane = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "jane-ext", email = "jane@acme.com", firstname = "Jane", lastname = "Doe")
        val agentId: UUID = UUID.nameUUIDFromBytes("Astra".toByteArray())
        val texts = ChatBridgeTexts(product = "Whoz", assistant = "Astra")

        /** The proactive API of the bridge as a fake that posts for real: it remembers each message and the thread the bridge gave it. */
        class FakeBridgeMessages : ChatBridgeMessageClient {
            val posted = java.util.concurrent.ConcurrentHashMap<String, String>()
            val threadOf = java.util.concurrent.ConcurrentHashMap<String, String>()
            val sends = CopyOnWriteArrayList<String>()
            private val next = AtomicInteger(881000)

            override fun send(
                messageId: String,
                tenantId: String,
                email: String,
                answerId: String,
                markdown: String,
            ): ProactiveResult {
                sends += messageId
                val existing = posted[messageId]
                return when {
                    existing == null -> {
                        posted[messageId] = markdown
                        threadOf[messageId] = "1797426563.${next.incrementAndGet()}"
                        ProactiveResult.Accepted()
                    }

                    existing == markdown -> ProactiveResult.Accepted()
                    else -> ProactiveResult.Conflict
                }
            }

            override fun status(messageId: String): ProactiveResult =
                threadOf[messageId]?.let { ProactiveResult.Accepted(ProactiveStatus("SENT", it)) } ?: ProactiveResult.Unknown
        }

        class Recording : ChatBridgeAnswerClient {
            val posted = CopyOnWriteArrayList<AnswerCallback>()

            override fun post(callback: AnswerCallback) {
                posted += callback
            }

            fun markdown(i: Int) = posted[i].answers.single().markdown
        }

        /** A whole AgentOS in memory; [repository] and [events] are what a restart keeps. */
        class World(
            val repository: CaseRepository = InMemoryCaseRepository(),
            val events: CaseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
            val slackPerMessage: Boolean = false,
            val bridge: FakeBridgeMessages = FakeBridgeMessages(),
        ) {
            val turns = AtomicInteger()

            /** The display name the stubbed agent signs its messages with: what the real agents put in `Actor.displayName`. */
            @Volatile var authorName = "Astra"
            val client = Recording()
            val granted = CopyOnWriteArrayList<Pair<String, String>>()
            private val agent: Agent =
                mockk {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns "Astra"
                    every { id } returns agentId
                    every { llmProvider } returns "p"
                    every { llmModel } returns "m"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        val n = turns.incrementAndGet()
                        flow {
                            emit(
                                MessageEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    actor = io.whozoss.agentos.sdk.actor.Actor(id = agentId.toString(), displayName = authorName, role = ActorRole.AGENT),
                                    content = listOf(MessageContent.Text("reply of turn $n")),
                                ),
                            )
                            emit(AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "Astra"))
                        }
                    }
                }
            private val userService =
                mockk<UserService> {
                    every { findById(jane.id) } returns jane
                    every { getById(jane.id) } returns jane
                    every { findActiveByEmail(any()) } returns listOf(jane)
                }
            private val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { findByExternalId("acme-42") } returns namespace
                    every { resolveRunCostThreshold(any()) } returns null
                }
            private val permissionService =
                mockk<PermissionService>(relaxed = true) {
                    every { hasPermission(any(), any(), any(), any()) } returns true
                    every { grantPermission(any(), any(), any(), any()) } answers { granted += firstArg<String>() to thirdArg<String>() }
                }
            private val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns "Astra"
                    coEvery { findAgentByName("Astra", any(), any()) } returns agent
                }
            val caseService =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService =
                        mockk<AgentConfigService> {
                            every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers {
                                listOf(AgentConfig(namespaceId = firstArg(), name = "Astra"))
                            }
                        },
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = repository,
                    caseEventService = events,
                    userService = userService,
                    namespaceService = namespaceService,
                    caseConfig = CaseConfigProperties(),
                    permissionService = permissionService,
                    promptService = mockk<PromptService>(relaxed = true) { every { findEffective(any(), any()) } returns emptyList() },
                    caseNamingService = mockk(relaxed = true),
                    limitsConfig = LimitsConfigProperties(),
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                )
            val properties =
                ChatBridgeProperties(
                    enabled = true,
                    inboundToken = "token",
                    signingSecret = "secret-0123456789abcdef-0123456789abcdef",
                    answerUrl = "https://bridge.example.com/product/answers",
                    watchTimeoutSeconds = 10,
                    slackConversationPerMessage = slackPerMessage,
                )
            val processor =
                ChatBridgeEventProcessor(
                    userService = userService,
                    permissionService = permissionService,
                    namespaceService = namespaceService,
                    agentService = agentService,
                    agentConfigProperties = AgentConfigProperties(agentName = "Astra"),
                    userSessionContextResolver = UserSessionContextResolver(),
                    caseService = caseService,
                    caseEventService = events,
                    runCostService = mockk<RunCostService> { every { isPaused(any()) } returns false },
                    answerClient = client,
                    properties = properties,
                    cacheManager = ChatBridgeCacheConfiguration.cacheManagerOf(properties, java.time.Clock.systemUTC()),
                    messageClient = bridge,
                    statusPollIntervalMs = 1,
                )

            fun cases(): List<Case> = repository.findByParent(namespaceId)

            fun userMessages(caseId: UUID) =
                events.findByParent(caseId).filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.USER }

            fun awaitIdle(caseId: UUID) = runBlocking { withTimeout(10_000) { while (caseService.getById(caseId).status != CaseStatus.IDLE || caseService.findActiveRuntime(caseId)?.isRunning() == true) delay(10) } }
        }

        fun event(
            eventId: String,
            text: String = "hello",
            threadId: String? = null,
        ) = ChatBridgeEvent(
            eventId = eventId,
            type = ChatBridgeEvent.EventType.MESSAGE,
            identity = ChatBridgeEvent.Identity(email = "jane@acme.com"),
            input = ChatBridgeEvent.Input(type = ChatBridgeEvent.InputType.TEXT, text = text),
            tenant = ChatBridgeEvent.Tenant(id = "acme-42"),
            conversation = ChatBridgeEvent.Conversation(channel = "SLACK", threadId = threadId),
        )

        fun slackEvent(
            eventId: String,
            ts: String? = null,
            threadId: String? = null,
            text: String = "hello",
        ) = event(eventId, text, threadId).let {
            it.copy(input = it.input?.copy(messageId = ts?.let { t -> "D0CPJRK0L9E/$t" }))
        }

        "the first message creates the case, the second continues it with one more turn and is answered by that turn" {
            val w = World()

            runBlocking { w.processor.process(event("e1", "one")) }
            val case = w.cases().single()
            w.awaitIdle(case.id)
            runBlocking { w.processor.process(event("e2", "two")) }
            w.awaitIdle(case.id)

            w.cases().size shouldBe 1
            case.externalThreadId shouldBe "chat-bridge:SLACK"
            case.metadata.createdBy shouldBe jane.id.toString()
            case.title shouldBe "Astra on Slack"
            w.granted shouldContainExactly listOf(jane.id.toString() to case.id.toString())
            w.turns.get() shouldBe 2
            w.userMessages(case.id).map { (it.content.single() as MessageContent.Text).content } shouldContainExactly listOf("one", "two")
            w.client.posted.map { it.eventId } shouldContainExactly listOf("e1", "e2")
            w.client.markdown(0) shouldBe "[Astra] reply of turn 1"
            w.client.markdown(1) shouldBe "[Astra] reply of turn 2"
        }

        "FLAG ON, end to end: A and B are two cases, a thread reply under A's BOT message continues A with ONE new turn and its reply, a reply under B's own message continues B" {
            val w = World(slackPerMessage = true)

            runBlocking { w.processor.process(slackEvent("a", "1797421248.600609")) }
            val caseA = w.cases().single()
            w.awaitIdle(caseA.id)
            runBlocking { w.processor.process(slackEvent("b", "1797421300.100200")) }
            val caseB = w.cases().single { it.id != caseA.id }
            w.awaitIdle(caseB.id)

            caseA.externalThreadId shouldBe "chat-bridge:SLACK:1797421248.600609"
            caseB.externalThreadId shouldBe "chat-bridge:SLACK:1797421300.100200"
            w.client.posted.map { it.answers } shouldContainExactly listOf(emptyList(), emptyList())
            w.bridge.posted["agentos-case-${caseA.id}"] shouldBe "[Astra] reply of turn 1"
            w.bridge.posted["agentos-case-${caseB.id}"] shouldBe "[Astra] reply of turn 2"

            val botThreadOfA = w.bridge.threadOf.getValue("agentos-case-${caseA.id}")
            runBlocking { w.processor.process(slackEvent("ra", threadId = botThreadOfA, ts = "1797429000.000001", text = "more on A")) }
            w.awaitIdle(caseA.id)
            runBlocking { w.processor.process(slackEvent("rb", threadId = "1797421300.100200", ts = "1797429000.000002", text = "more on B")) }
            w.awaitIdle(caseB.id)

            w.cases().size shouldBe 2
            w.userMessages(caseA.id).map { (it.content.single() as MessageContent.Text).content } shouldContainExactly listOf("hello", "more on A")
            w.userMessages(caseB.id).map { (it.content.single() as MessageContent.Text).content } shouldContainExactly listOf("hello", "more on B")
            w.turns.get() shouldBe 4
            w.client.posted[2].answers.single().markdown shouldBe "[Astra] reply of turn 3"
            w.client.posted[2].answers.single().answerId shouldBe caseA.id.toString()
            w.client.posted[3].answers.single().markdown shouldBe "[Astra] reply of turn 4"
            w.client.posted[3].answers.single().answerId shouldBe caseB.id.toString()
        }

        "FLAG ON, a restart between the 202 and the store: the reply under the bot message is found lazily, by the exact thread id the bridge reports" {
            val w = World(slackPerMessage = true)
            runBlocking { w.processor.process(slackEvent("a", "1797421248.600609")) }
            val caseA = w.cases().single()
            w.awaitIdle(caseA.id)
            runBlocking { w.processor.process(slackEvent("b", "1797421300.100200")) }
            val caseB = w.cases().single { it.id != caseA.id }
            w.awaitIdle(caseB.id)
            // The key learned after the answer is lost: nothing stored.
            w.repository.save(w.repository.findByIds(listOf(caseA.id)).single().copy(externalReplyThreadId = null))
            w.repository.save(w.repository.findByIds(listOf(caseB.id)).single().copy(externalReplyThreadId = null))
            val restarted = World(repository = w.repository, events = w.events, slackPerMessage = true, bridge = w.bridge)

            runBlocking { restarted.processor.process(slackEvent("ra", threadId = w.bridge.threadOf.getValue("agentos-case-${caseA.id}"), ts = "1797429000.000001")) }
            restarted.awaitIdle(caseA.id)

            restarted.cases().size shouldBe 2
            restarted.userMessages(caseA.id).size shouldBe 2
            restarted.userMessages(caseB.id).size shouldBe 1
            restarted.repository.findByIds(listOf(caseA.id)).single().externalReplyThreadId shouldBe "chat-bridge:SLACK:" + w.bridge.threadOf.getValue("agentos-case-${caseA.id}")
        }

        "FLAG ON, a replay of a top-level event after a restart: one case, one user message, the same proactive message id, and nothing posted twice" {
            val w = World(slackPerMessage = true)
            runBlocking { w.processor.process(slackEvent("a", "1797421248.600609")) }
            val case = w.cases().single()
            w.awaitIdle(case.id)
            val restarted = World(repository = w.repository, events = w.events, slackPerMessage = true, bridge = w.bridge)

            runBlocking { restarted.processor.process(slackEvent("a", "1797421248.600609")) }

            restarted.cases().size shouldBe 1
            w.userMessages(case.id).size shouldBe 1
            w.bridge.sends shouldContainExactly listOf("agentos-case-${case.id}", "agentos-case-${case.id}")
            w.bridge.posted.size shouldBe 1
            restarted.client.posted.single().answers shouldBe emptyList()
        }

        "FLAG OFF, end to end: two Slack top-level messages are one conversation, answered by callback, and no proactive call is made" {
            val w = World()

            runBlocking { w.processor.process(slackEvent("a", "1797421248.600609")) }
            val case = w.cases().single()
            w.awaitIdle(case.id)
            runBlocking { w.processor.process(slackEvent("b", "1797421300.100200")) }
            w.awaitIdle(case.id)

            w.cases().size shouldBe 1
            case.externalThreadId shouldBe "chat-bridge:SLACK"
            w.bridge.sends shouldBe emptyList()
            w.client.markdown(0) shouldBe "[Astra] reply of turn 1"
            w.client.markdown(1) shouldBe "[Astra] reply of turn 2"
        }

        "the reply carries the real name of the responding agent, and its replay after a restart posts the same text with one prefix" {
            val w = World()
            w.authorName = "ProfileCaretaker"

            runBlocking { w.processor.process(event("e1")) }
            val case = w.cases().single()
            w.awaitIdle(case.id)
            val restarted = World(repository = w.repository, events = w.events)
            runBlocking { restarted.processor.process(event("e1")) }

            w.client.markdown(0) shouldBe "[ProfileCaretaker] reply of turn 1"
            restarted.client.markdown(0) shouldBe "[ProfileCaretaker] reply of turn 1"
            restarted.client.markdown(0).split("[ProfileCaretaker]").size shouldBe 2
        }

        "an agent with no usable name gives a reply with no prefix and no brackets, through the real service" {
            val w = World()
            w.authorName = "[]"

            runBlocking { w.processor.process(event("e1")) }
            w.awaitIdle(w.cases().single().id)

            w.client.markdown(0) shouldBe "reply of turn 1"
        }

        "a new thread is a new case, and the first conversation goes on in its own" {
            val w = World()

            runBlocking { w.processor.process(event("e1")) }
            val channel = w.cases().single()
            w.awaitIdle(channel.id)
            runBlocking { w.processor.process(event("e2", threadId = "t1")) }
            val thread = w.cases().single { it.id != channel.id }
            w.awaitIdle(thread.id)
            runBlocking { w.processor.process(event("e3")) }
            w.awaitIdle(channel.id)

            thread.externalThreadId shouldBe "chat-bridge:SLACK:t1"
            w.userMessages(channel.id).size shouldBe 2
            w.userMessages(thread.id).size shouldBe 1
            w.client.posted.map { it.answers.single().answerId } shouldContainExactly listOf(channel.id, thread.id, channel.id).map { it.toString() }
        }

        "a replay of the first event posts the reply that was logged, and stores no message and runs no turn" {
            val w = World()
            runBlocking { w.processor.process(event("e1")) }
            val case = w.cases().single()
            w.awaitIdle(case.id)
            runBlocking { w.processor.process(event("e2")) }
            w.awaitIdle(case.id)
            val turnsBefore = w.turns.get()
            val messagesBefore = w.events.findByParent(case.id).size

            // A restart: the cache is empty, the database stays.
            val restarted = World(repository = w.repository, events = w.events)
            runBlocking { restarted.processor.process(event("e1", "one again")) }

            restarted.client.markdown(0) shouldBe "[Astra] reply of turn 1"
            restarted.client.posted.single().answers.single().answerId shouldBe case.id.toString()
            w.turns.get() shouldBe turnsBefore
            restarted.turns.get() shouldBe 0
            w.events.findByParent(case.id).size shouldBe messagesBefore
            restarted.cases().size shouldBe 1
        }

        "a replay of the same event in the same process is dropped by the cache, a second post never happens" {
            val w = World()

            w.processor.accept(event("e1")) shouldBe true
            runBlocking { withTimeout(10_000) { while (w.client.posted.isEmpty()) delay(10) } }
            w.processor.accept(event("e1")) shouldBe false

            w.cases().size shouldBe 1
            w.client.posted.size shouldBe 1
        }

        "a replay whose turn was lost with its process is answered with the stuck text at once, and adds nothing" {
            val w = World()
            runBlocking { w.processor.process(event("e1")) }
            val case = w.cases().single()
            w.awaitIdle(case.id)
            // The process died while the turn ran: the case says RUNNING, nobody runs it, and the reply never came.
            val reply = w.events.findByParent(case.id).filter { it is MessageEvent && it.actor.role == ActorRole.AGENT || it is AgentFinishedEvent }
            reply.forEach { w.events.delete(it.id) }
            w.repository.save(w.caseService.getById(case.id).copy(status = CaseStatus.RUNNING))
            val messagesBefore = w.events.findByParent(case.id).size

            val restarted = World(repository = w.repository, events = w.events)
            val started = System.currentTimeMillis()
            runBlocking { restarted.processor.process(event("e1")) }

            restarted.client.markdown(0) shouldBe texts.stuck
            (System.currentTimeMillis() - started < 5_000) shouldBe true
            restarted.turns.get() shouldBe 0
            w.events.findByParent(case.id).size shouldBe messagesBefore
        }

        "a message to a case a restart left RUNNING is told it did not finish and adds nothing: it is stuck" {
            val w = World()
            runBlocking { w.processor.process(event("e1")) }
            val case = w.cases().single()
            w.awaitIdle(case.id)
            w.repository.save(w.caseService.getById(case.id).copy(status = CaseStatus.RUNNING))
            val restarted = World(repository = w.repository, events = w.events)
            val messagesBefore = w.events.findByParent(case.id).size

            runBlocking { restarted.processor.process(event("e2")) }

            restarted.client.markdown(0) shouldBe texts.stuck
            w.events.findByParent(case.id).size shouldBe messagesBefore
            restarted.cases().size shouldBe 1
        }
    })
