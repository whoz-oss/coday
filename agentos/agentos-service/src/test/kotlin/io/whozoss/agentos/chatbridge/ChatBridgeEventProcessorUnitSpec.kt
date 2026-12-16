package io.whozoss.agentos.chatbridge

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.caseFlow.ChatBridgeSendResult
import io.whozoss.agentos.caseFlow.TurnGuard
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.caseFlow.SessionContextKeys
import io.whozoss.agentos.config.ObjectMapperConfiguration
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextProvider
import io.whozoss.agentos.sdk.scheduledPrompt.UserContextResult
import io.whozoss.agentos.usage.RunCostService
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.springframework.cache.caffeine.CaffeineCache
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [ChatBridgeEventProcessor], through `process` (the work of one event) and `accept` (the claim of its
 * id). No Spring context, no network. `Fixture` is a small world: one user who reads the namespace of tenant `acme-42` and
 * has a usable default agent there, a case service that keeps its cases, grants and event log (so that a second message
 * really finds the case of the first), turns that end IDLE with an answer, and a client that records. The user service
 * knows `findActiveByEmail` only, so any other way to resolve or create a user fails the event.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatBridgeEventProcessorUnitSpec :
    StringSpec({
        val texts = ChatBridgeTexts(product = "Whoz", assistant = "Astra")
        val namespaceId: UUID = UUID.randomUUID()
        val namespace = Namespace(metadata = EntityMetadata(id = namespaceId), name = "Acme", externalId = "acme-42")
        val otherNamespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Beta", externalId = "beta-7")
        val jane = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "jane-ext", email = "jane@acme.com", firstname = "Jane", lastname = "Doe")
        val bob = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "bob-ext", email = "bob@acme.com", firstname = "Bob", lastname = "Roe")
        val linkTemplate = "https://astra.example.com/agentos/home?ns={namespaceId}&case={caseId}"

        fun agentTurn(
            caseId: UUID,
            answer: String,
        ): List<CaseEvent> {
            val agent = Actor(id = UUID.randomUUID().toString(), displayName = "Astra", role = ActorRole.AGENT)
            return listOf(
                MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = agent, content = listOf(MessageContent.Text(answer))),
                AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Astra"),
            )
        }

        fun webMessage(
            caseId: UUID,
            text: String,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor(id = jane.id.toString(), displayName = "Jane", role = ActorRole.USER),
            content = listOf(MessageContent.Text(text)),
        )

        /** A clock the tests move. */
        class MovableClock(
            private var now: Instant = Instant.parse("2026-01-01T09:00:00Z"),
        ) : Clock() {
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId?) = this

            override fun instant(): Instant = now

            fun advance(by: Duration) {
                now = now.plus(by)
            }
        }

        /** Records what would have been posted to the bridge. */
        class RecordingClient(
            val calls: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        ) : ChatBridgeAnswerClient {
            val posted = CopyOnWriteArrayList<AnswerCallback>()
            var failure: Throwable? = null

            var refusals = 0

            override fun post(callback: AnswerCallback) {
                calls += if (callback.answers.isEmpty()) "close" else "answer"
                posted += callback
                failure?.let { throw it }
            }

            override fun postDelivered(callback: AnswerCallback): Boolean {
                post(callback)
                return if (refusals > 0) {
                    refusals--
                    false
                } else {
                    true
                }
            }

            fun markdownOf(index: Int = 0): String = posted[index].answers.single().markdown
        }

        class ProactiveCall(
            val messageId: String,
            val tenantId: String,
            val email: String,
            val channel: String,
            val answerId: String,
            val markdown: String,
        )

        /**
         * The proactive API of the bridge, as a fake: it records what is sent, answers sends from [sendResults] (the last one repeats)
         * and answers each status from [statusOf]. It remembers the markdown per message id, so that a replay is idempotent.
         */
        class FakeMessageClient(
            private val calls: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        ) : ChatBridgeMessageClient {
            val sends = CopyOnWriteArrayList<ProactiveCall>()
            val statusAsked = CopyOnWriteArrayList<String>()
            var sendResults: List<ProactiveResult> = listOf(ProactiveResult.Accepted())
            var statusOf: (String) -> ProactiveResult = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.QUEUED, null)) }
            var sendThrows: Throwable? = null
            var statusThrows: Throwable? = null

            override fun send(
                messageId: String,
                tenantId: String,
                email: String,
                channel: String,
                answerId: String,
                markdown: String,
            ): ProactiveResult {
                sends += ProactiveCall(messageId, tenantId, email, channel, answerId, markdown)
                calls += "send"
                sendThrows?.let { throw it }
                return sendResults[minOf(sends.size - 1, sendResults.size - 1)]
            }

            override fun status(messageId: String): ProactiveResult {
                statusAsked += messageId
                calls += "status"
                statusThrows?.let { throw it }
                return statusOf(messageId)
            }
        }

        class SentCall(
            val caseId: UUID,
            val actor: Actor,
            val content: List<MessageContent>,
            val eventId: UUID,
            val sessionContext: Map<String, Any?>?,
        )

        class Database {
            val cases = ConcurrentHashMap<UUID, Case>()
            val order = CopyOnWriteArrayList<UUID>()
            val grants: MutableSet<Pair<String, UUID>> = ConcurrentHashMap.newKeySet()
            val log = ConcurrentHashMap<UUID, CopyOnWriteArrayList<CaseEvent>>()
        }

        class Fixture(
            val properties: ChatBridgeProperties =
                ChatBridgeProperties(
                    enabled = true,
                    inboundToken = "token",
                    signingSecret = "secret",
                    answerUrl = "https://bridge.example.com/product/answers",
                    watchTimeoutSeconds = 4,
                ),
            provider: UserContextProvider? = null,
            val clock: MovableClock = MovableClock(),
            /** Shared with another fixture, to simulate a restart: the database stays, the cache and the memory go. */
            val database: Database = Database(),
            val lazyBudgetMs: Long = 4_000L,
        ) {
            val created = CopyOnWriteArrayList<Case>()
            val deleted = CopyOnWriteArrayList<UUID>()
            val reopened = CopyOnWriteArrayList<UUID>()
            val sent = CopyOnWriteArrayList<SentCall>()
            val client = RecordingClient()
            val messages = FakeMessageClient(client.calls)
            val meters = io.micrometer.core.instrument.simple.SimpleMeterRegistry()
            private val turns = AtomicInteger()

            fun counted(
                name: String,
                tag: String,
                value: String,
            ): Int = meters.find(name).tag(tag, value).counter()?.count()?.toInt() ?: 0

            /** What the user service finds for an email: by default, jane. */
            var usersFound: List<User> = listOf(jane)
            var canReadNamespace = true

            /** The namespaces the user reads, null for all of them (when [canReadNamespace]). */
            var readable: Set<UUID>? = null
            var namespacesByExternalId: Map<String, Namespace> = mapOf("acme-42" to namespace, "beta-7" to otherNamespace)
            var defaultAgent: String? = "Astra"
            var grantFailure: Throwable? = null
            var sendFailure: Throwable? = null
            var reopenFailure: Throwable? = null

            /** The live runtime of a case, null when it already ended and was evicted. */
            var runtime: CaseRuntime? = null

            var persistedStatus: CaseStatus? = CaseStatus.IDLE
            var costPaused = false

            var reply: (Int) -> String = { "You have 3 missions." }

            var after: ((caseId: UUID, turn: Int) -> List<CaseEvent>)? = null

            var userEvent: (caseId: UUID, eventId: UUID, text: String, actor: Actor) -> CaseEvent = { caseId, eventId, text, actor ->
                MessageEvent(metadata = EntityMetadata(id = eventId), namespaceId = namespaceId, caseId = caseId, actor = actor, content = listOf(MessageContent.Text(text)))
            }

            var sendOverride: ((UUID) -> ChatBridgeSendResult?)? = null

            /** Runs inside `sendChatBridgeMessage`, before it answers: a message that lands meanwhile, or a failure after the launch. */
            var duringSend: ((UUID) -> Unit)? = null

            var duringCreate: (() -> Unit)? = null

            private fun lastLog(): List<CaseEvent> = database.order.lastOrNull()?.let { database.log[it] }.orEmpty()

            fun runtimeWith(
                status: MutableStateFlow<CaseStatus>,
                rehydratedInFlight: Boolean = false,
            ): CaseRuntime =
                mockk {
                    every { statusFlow } returns status
                    every { this@mockk.rehydratedInFlight } returns rehydratedInFlight
                    every { loggedEvents() } answers { lastLog() }
                }

            fun setStatus(
                caseId: UUID,
                status: CaseStatus,
            ) {
                database.cases[caseId] = database.cases.getValue(caseId).copy(status = status)
            }

            fun grantedOn(caseId: UUID) = database.grants.filter { it.second == caseId }.map { it.first }

            fun cases(): List<Case> = database.order.map { database.cases.getValue(it) }

            val userService =
                mockk<UserService> {
                    every { findActiveByEmail(any()) } answers { usersFound }
                }
            val permissionService =
                mockk<PermissionService> {
                    every { hasPermission(any(), EntityType.NAMESPACE, any(), Action.READ) } answers {
                        canReadNamespace && readable?.contains(UUID.fromString(thirdArg())) != false
                    }
                    every { grantPermission(any(), any(), any(), any()) } answers {
                        grantFailure?.let { throw it }
                        database.grants += firstArg<String>() to UUID.fromString(thirdArg())
                        Unit
                    }
                }
            val namespaceService =
                mockk<NamespaceService> {
                    every { findByExternalId(any()) } answers { namespacesByExternalId[firstArg()] }
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } answers { defaultAgent }
                }
            val runCostService =
                mockk<RunCostService> {
                    every { isPaused(any()) } answers { costPaused }
                }
            val caseService =
                mockk<CaseService>(relaxed = true) {
                    every { create(any()) } answers {
                        firstArg<Case>().also {
                            database.cases[it.id] = it
                            database.order += it.id
                            created += it
                            duringCreate?.invoke()
                        }
                    }
                    every { findLatestByExternalThreadId(any(), any(), any()) } answers {
                        val (ns, creator, key) = Triple(firstArg<UUID>(), secondArg<UUID>().toString(), thirdArg<String>())
                        database.order.reversed().map { database.cases.getValue(it) }.firstOrNull {
                            it.namespaceId == ns && it.externalThreadId == key && it.metadata.createdBy == creator &&
                                !it.metadata.removed && (creator to it.id) in database.grants
                        }
                    }
                    every { findLatestByExternalReplyThreadId(any(), any(), any()) } answers {
                        val (ns, creator, key) = Triple(firstArg<UUID>(), secondArg<UUID>().toString(), thirdArg<String>())
                        database.order.reversed().map { database.cases.getValue(it) }.firstOrNull {
                            it.namespaceId == ns && it.externalReplyThreadId == key && it.metadata.createdBy == creator &&
                                !it.metadata.removed && (creator to it.id) in database.grants
                        }
                    }
                    every { findReplyCandidates(any(), any(), any(), any()) } answers {
                        val (ns, creator, prefix) = Triple(firstArg<UUID>(), secondArg<UUID>().toString(), thirdArg<String>())
                        database.order.reversed().map { database.cases.getValue(it) }.filter {
                            it.namespaceId == ns && it.externalThreadId?.startsWith(prefix) == true &&
                                it.externalReplyThreadId == null && it.metadata.createdBy == creator && !it.metadata.removed && (creator to it.id) in database.grants
                        }.take(arg<Int>(3))
                    }
                    every { setExternalReplyThreadId(any(), any()) } answers {
                        database.cases[firstArg()]?.let { database.cases[it.id] = it.copy(externalReplyThreadId = secondArg()) }
                    }
                    every { delete(any()) } answers {
                        deleted += firstArg<UUID>()
                        database.cases[firstArg()]?.let { database.cases[it.id] = it.copy(metadata = it.metadata.copy(removed = true)) }
                        true
                    }
                    every { reopenCase(any()) } answers {
                        reopenFailure?.let { throw it }
                        reopened += firstArg<UUID>()
                        setStatus(firstArg(), CaseStatus.IDLE)
                        database.cases.getValue(firstArg())
                    }
                    every { sendChatBridgeMessage(any(), any(), any(), any(), any()) } answers {
                        val caseId = firstArg<UUID>()
                        val actor = secondArg<Actor>()
                        val content = thirdArg<List<MessageContent>>()
                        val eventId = arg<UUID>(3)
                        sent += SentCall(caseId, actor, content, eventId, arg(4))
                        sendFailure?.let { throw it }
                        duringSend?.invoke(caseId)
                        sendOverride?.invoke(caseId) ?: run {
                            val n = turns.getAndIncrement()
                            val text = content.filterIsInstance<MessageContent.Text>().joinToString("") { it.content }
                            val events = database.log.getOrPut(caseId) { CopyOnWriteArrayList() }
                            events += userEvent(caseId, eventId, text, actor)
                            events += after?.invoke(caseId, n) ?: agentTurn(caseId, reply(n))
                            setStatus(caseId, persistedStatus ?: CaseStatus.IDLE)
                            ChatBridgeSendResult.Accepted(eventId)
                        }
                    }
                    every { findActiveRuntime(any()) } answers { runtime }
                    every { findById(any(), any()) } answers {
                        database.cases[firstArg()]?.takeIf { persistedStatus != null }
                    }
                }
            val caseEventService =
                mockk<CaseEventService>(relaxed = true) {
                    every { findByParent(any()) } answers { database.log[firstArg()].orEmpty() }
                    every { findById(any(), any()) } answers { database.log.values.flatten().firstOrNull { it.id == firstArg<UUID>() } }
                }
            val processor =
                ChatBridgeEventProcessor(
                    userService = userService,
                    permissionService = permissionService,
                    namespaceService = namespaceService,
                    agentService = agentService,
                    agentConfigProperties = AgentConfigProperties(agentName = "Astra"),
                    userSessionContextResolver = UserSessionContextResolver(provider),
                    caseService = caseService,
                    caseEventService = caseEventService,
                    runCostService = runCostService,
                    answerClient = client,
                    properties = properties,
                    cacheManager = ChatBridgeCacheConfiguration.cacheManagerOf(properties, clock),
                    scope = CoroutineScope(UnconfinedTestDispatcher()),
                    messageClient = messages,
                    meterRegistry = meters,
                    statusPollIntervalMs = 1,
                    lazyBudgetMs = lazyBudgetMs,
                )

            fun markdown(index: Int = 0): String = client.markdownOf(index)
        }

        fun event(
            eventId: String = "event-1",
            email: String? = "jane@acme.com",
            text: String = "What are my missions?",
            tenantId: String? = "acme-42",
            channel: String? = "SLACK",
            threadId: String? = null,
            messageId: String? = null,
        ) = ChatBridgeEvent(
            eventId = eventId,
            type = ChatBridgeEvent.EventType.MESSAGE,
            identity = ChatBridgeEvent.Identity(email = email),
            input = ChatBridgeEvent.Input(type = ChatBridgeEvent.InputType.TEXT, text = text, messageId = messageId),
            tenant = tenantId?.let { ChatBridgeEvent.Tenant(id = it) },
            conversation = ChatBridgeEvent.Conversation(channel = channel, threadId = threadId),
        )

        "the user is given ADMIN on the case, so that it is listed in their conversations" {
            runTest {
                val f = Fixture()

                f.processor.process(event())

                verify(exactly = 1) {
                    f.permissionService.grantPermission(jane.id.toString(), EntityType.CASE, f.created.single().id.toString(), PermissionRelation.ADMIN)
                }
            }
        }

        "the final message of the agent is posted once, with the event id of the request and the id of the case" {
            runTest {
                val f = Fixture()

                f.processor.process(event(eventId = "event-42"))

                f.client.posted.size shouldBe 1
                f.client.posted.single().eventId shouldBe "event-42"
                f.client.posted.single().sequence shouldBe 0
                f.client.posted.single().last shouldBe true
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
                f.markdown() shouldBe "[Astra] You have 3 missions."
            }
        }

        "the email is matched as the bridge sends it, trimmed, and the lookup is the only way to a user" {
            runTest {
                val f = Fixture()
                val emailSlot = slot<String>()
                every { f.userService.findActiveByEmail(capture(emailSlot)) } returns listOf(jane)

                f.processor.process(event(email = "  Jane@Acme.com "))

                emailSlot.captured shouldBe "Jane@Acme.com"
                f.created.size shouldBe 1
            }
        }

        "the preferred language of the user is part of the context of the first message" {
            runTest {
                val f = Fixture()
                f.usersFound = listOf(jane.copy(preferredLanguage = "fr"))

                f.processor.process(event())

                f.sent.single().sessionContext shouldBe mapOf(SessionContextKeys.PREFERRED_LANGUAGE to "fr")
            }
        }

        "the context of the context provider is resolved for the user in the namespace of the tenant and sent with the message" {
            runTest {
                val asked = mutableListOf<Pair<String, UUID>>()
                val provider =
                    mockk<UserContextProvider> {
                        every { provideUserContext(any(), any()) } answers {
                            asked += firstArg<String>() to secondArg<UUID>()
                            UserContextResult.Success(mapOf("userContext" to mapOf("talentId" to "t1")))
                        }
                    }
                val f = Fixture(provider = provider)

                f.processor.process(event())

                asked shouldContainExactly listOf(jane.externalId to namespaceId)
                f.sent.single().sessionContext shouldBe mapOf("userContext" to mapOf("talentId" to "t1"))
            }
        }

        "the text is sent as written: a leading mention is passed on unchanged, and no agent is prefixed" {
            runTest {
                val f = Fixture()

                f.processor.process(event(text = "@Other what is my day?"))

                f.sent.single().content shouldBe listOf(MessageContent.Text("@Other what is my day?"))
            }
        }

        "the case is created in the namespace the tenant id designates, whichever the other namespaces" {
            runTest {
                val f = Fixture()

                f.processor.process(event(eventId = "e1", tenantId = "acme-42"))
                f.processor.process(event(eventId = "e2", tenantId = "beta-7"))

                f.created.map { it.namespaceId } shouldContainExactly listOf(namespaceId, otherNamespace.id)
                verify(exactly = 1) { f.agentService.resolveAgentName("Astra", otherNamespace.id, jane.id) }
            }
        }

        "an email that matches no user gets the account-not-found text, no case, and no user is created" {
            runTest {
                val f = Fixture()
                f.usersFound = emptyList()

                f.processor.process(event())

                f.created shouldContainExactly emptyList()
                f.markdown() shouldBe texts.accountNotFound
                f.client.posted.single().answers.single().answerId shouldBe null
                verify(exactly = 0) { f.userService.resolveOrCreateByExternalId(any()) }
                verify(exactly = 0) { f.userService.createByExternalIds(any()) }
                verify(exactly = 0) { f.userService.create(any()) }
                verify(exactly = 0) { f.userService.getCurrentUser() }
            }
        }

        "an email that matches several users is not guessed: account-not-found, no case" {
            runTest {
                val f = Fixture()
                f.usersFound = listOf(jane, jane.copy(metadata = EntityMetadata(id = UUID.randomUUID())))

                f.processor.process(event())

                f.created shouldContainExactly emptyList()
                f.markdown() shouldBe texts.accountNotFound
            }
        }

        "a message without an email, or with a blank one, is not looked up at all" {
            runTest {
                val f = Fixture()

                f.processor.process(event(eventId = "e1", email = null))
                f.processor.process(event(eventId = "e2", email = "   "))
                f.processor.process(event(eventId = "e3").copy(identity = null))

                f.created shouldContainExactly emptyList()
                f.client.posted.map { it.answers.single().markdown }.toSet() shouldBe setOf(texts.accountNotFound)
                f.client.posted.size shouldBe 3
                verify(exactly = 0) { f.userService.findActiveByEmail(any()) }
            }
        }

        "a user who cannot read the namespace gets the access-denied text and no case" {
            runTest {
                val f = Fixture()
                f.canReadNamespace = false

                f.processor.process(event())

                f.created shouldContainExactly emptyList()
                f.markdown() shouldBe texts.accessDenied
                verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
            }
        }

        "a user without a usable default agent in the namespace gets the no-agent text and no case" {
            runTest {
                val f = Fixture()
                f.defaultAgent = null

                f.processor.process(event())

                f.created shouldContainExactly emptyList()
                f.markdown() shouldBe texts.noAgent
                verify(exactly = 1) { f.agentService.resolveAgentName("Astra", namespaceId, jane.id) }
                verify(exactly = 0) { f.permissionService.grantPermission(any(), any(), any(), any()) }
            }
        }

        "a tenant id that is absent, blank or malformed is a misconfigured bridge: one message, no case, no lookup at all" {
            runTest {
                val f = Fixture()
                f.usersFound = emptyList()
                val tenants =
                    listOf(null, "", " ", " acme-42", "acme-42 ", "acme 42", "user:abc", "acme/42", "acme\n42", "é", "x".repeat(65))

                tenants.forEachIndexed { index, tenant -> f.processor.process(event(eventId = "e$index", tenantId = tenant)) }

                f.created shouldContainExactly emptyList()
                f.client.posted.size shouldBe tenants.size
                f.client.posted.map { it.answers.single().markdown }.toSet() shouldBe setOf(texts.bridgeMisconfigured)
                f.client.posted.map { it.answers.single().answerId }.toSet() shouldBe setOf(null)
                verify(exactly = 0) { f.namespaceService.findByExternalId(any()) }
                verify(exactly = 0) { f.userService.findActiveByEmail(any()) }
            }
        }

        "a tenant id of 1 to 64 letters, digits, dot, underscore and dash is looked up exactly as received" {
            runTest {
                val f = Fixture()
                val tenants = listOf("a", "A-b_c.9", "x".repeat(64))

                tenants.forEachIndexed { index, tenant -> f.processor.process(event(eventId = "e$index", tenantId = tenant)) }

                tenants.forEach { verify(exactly = 1) { f.namespaceService.findByExternalId(it) } }
                f.created shouldContainExactly emptyList()
            }
        }

        "the user is looked up before the namespace: an unknown user never reaches the namespace lookup" {
            runTest {
                val f = Fixture()
                f.usersFound = emptyList()

                f.processor.process(event())

                f.markdown() shouldBe texts.accountNotFound
                verify(exactly = 1) { f.userService.findActiveByEmail(any()) }
                verify(exactly = 0) { f.namespaceService.findByExternalId(any()) }
            }
        }

        "an unknown tenant and a user without read access get the very same text, and no case" {
            runTest {
                val unknownTenant = Fixture()
                val noRead = Fixture()
                noRead.canReadNamespace = false

                unknownTenant.processor.process(event(tenantId = "no-such-customer"))
                noRead.processor.process(event())

                unknownTenant.created shouldContainExactly emptyList()
                noRead.created shouldContainExactly emptyList()
                unknownTenant.markdown() shouldBe texts.accessDenied
                unknownTenant.client.posted.single() shouldBe noRead.client.posted.single()
                verify(exactly = 0) { unknownTenant.permissionService.hasPermission(any(), any(), any(), any()) }
                verify(exactly = 0) { unknownTenant.agentService.resolveAgentName(any(), any(), any()) }
            }
        }

        "the read access is checked on the namespace of the tenant, not on another one" {
            runTest {
                val f = Fixture()
                f.readable = setOf(namespaceId)

                f.processor.process(event(eventId = "e1", tenantId = "acme-42"))
                f.processor.process(event(eventId = "e2", tenantId = "beta-7"))

                f.created.map { it.namespaceId } shouldContainExactly listOf(namespaceId)
                f.markdown(1) shouldBe texts.accessDenied
                verify(exactly = 1) { f.permissionService.hasPermission(jane.id.toString(), EntityType.NAMESPACE, otherNamespace.id.toString(), Action.READ) }
            }
        }

        "each refusal posts exactly one message, in the order: tenant, user, namespace, read access, agent" {
            runTest {
                val f = Fixture()

                f.usersFound = emptyList()
                f.processor.process(event(eventId = "e1", tenantId = null))
                f.processor.process(event(eventId = "e2"))
                f.usersFound = listOf(jane)
                f.processor.process(event(eventId = "e3", tenantId = "unknown"))
                f.canReadNamespace = false
                f.processor.process(event(eventId = "e4"))
                f.canReadNamespace = true
                f.defaultAgent = null
                f.processor.process(event(eventId = "e5"))

                f.client.posted.map { it.eventId } shouldContainExactly listOf("e1", "e2", "e3", "e4", "e5")
                f.client.posted.map { it.answers.single().markdown } shouldContainExactly
                    listOf(texts.bridgeMisconfigured, texts.accountNotFound, texts.accessDenied, texts.accessDenied, texts.noAgent)
                f.created shouldContainExactly emptyList()
            }
        }

        "an event id already accepted is acknowledged again but processed once" {
            val f = Fixture()

            f.processor.accept(event(eventId = "dup")) shouldBe true
            f.processor.accept(event(eventId = "dup")) shouldBe false
            f.processor.accept(event(eventId = "dup")) shouldBe false

            f.created.size shouldBe 1
            f.client.posted.size shouldBe 1
        }

        "the same event id arriving concurrently creates one case and posts one answer" {
            val f = Fixture()

            val accepted =
                runBlocking {
                    (1..64).map { async(Dispatchers.Default) { f.processor.accept(event(eventId = "burst")) } }.awaitAll()
                }

            accepted.count { it } shouldBe 1
            f.created.size shouldBe 1
            f.client.posted.size shouldBe 1
        }

        "distinct event ids are all accepted" {
            val f = Fixture()

            (1..5).map { f.processor.accept(event(eventId = "e$it")) }.all { it } shouldBe true

            f.created.size shouldBe 1
            f.sent.size shouldBe 5
        }

        "an event without an id is never accepted: there would be nothing to answer it with" {
            val f = Fixture()

            f.processor.accept(event(eventId = "")) shouldBe false
            f.processor.accept(event().copy(eventId = null)) shouldBe false

            f.created shouldContainExactly emptyList()
            f.client.posted shouldContainExactly emptyList()
        }

        "an event id is forgotten after the time to live, so that a much later event with it is processed again" {
            val f = Fixture()

            f.processor.accept(event(eventId = "old")) shouldBe true
            f.clock.advance(Duration.ofMinutes(59))
            f.processor.accept(event(eventId = "old")) shouldBe false
            f.clock.advance(Duration.ofMinutes(2))
            f.processor.accept(event(eventId = "old")) shouldBe true
        }

        "the ids remembered are bounded: never more than the bound, and an id still held is still refused" {
            val f = Fixture(properties = Fixture().properties.copy(dedupMaxEntries = 3))
            val ids = (1..10).map { "e$it" }
            ids.forEach { f.processor.accept(event(eventId = it)) shouldBe true }
            val native = (f.processor.seen as CaffeineCache).nativeCache
            native.cleanUp()

            val held = native.asMap().keys.map { it.toString() }
            held.size.toLong() shouldBeLessThanOrEqual 3L
            held.isNotEmpty() shouldBe true
            held.forEach { f.processor.accept(event(eventId = it)) shouldBe false }
        }

        "two concurrent accepts of the same id yield exactly one true" {
            val f = Fixture()

            val results =
                runBlocking {
                    listOf(
                        async(Dispatchers.Default) { f.processor.accept(event(eventId = "pair")) },
                        async(Dispatchers.Default) { f.processor.accept(event(eventId = "pair")) },
                    ).awaitAll()
                }

            results.count { it } shouldBe 1
        }

        "a client that fails leaves the case created and does not break the next event" {
            val f = Fixture()
            f.client.failure = RuntimeException("bridge down")

            f.processor.accept(event(eventId = "e1")) shouldBe true
            f.client.failure = null
            f.processor.accept(event(eventId = "e2")) shouldBe true

            f.created.size shouldBe 1
            f.sent.size shouldBe 2
            f.deleted shouldContainExactly emptyList()
            f.client.posted.map { it.eventId } shouldContainExactly listOf("e1", "e2")
        }

        "a context that cannot be resolved creates no case, and the user is told" {
            runTest {
                listOf<UserContextResult>(
                    UserContextResult.PermanentFailure("404 secret upstream body"),
                    UserContextResult.TransientFailure("503 secret upstream body"),
                ).forEach { failure ->
                    val provider = mockk<UserContextProvider> { every { provideUserContext(any(), any()) } returns failure }
                    val f = Fixture(provider = provider)

                    f.processor.process(event())

                    f.created shouldContainExactly emptyList()
                    f.markdown() shouldBe texts.error
                    f.markdown() shouldNotContain "secret"
                }
            }
        }

        "a provider that throws is a context that cannot be resolved" {
            runTest {
                val provider = mockk<UserContextProvider> { every { provideUserContext(any(), any()) } throws RuntimeException("connection reset") }
                val f = Fixture(provider = provider)

                f.processor.process(event())

                f.created shouldContainExactly emptyList()
                f.markdown() shouldBe texts.error
            }
        }

        "when the ADMIN grant fails the case is deleted, nothing is sent to the agent, and the user is told" {
            runTest {
                val f = Fixture()
                f.grantFailure = RuntimeException("Neo4j unavailable")

                f.processor.process(event())

                f.deleted shouldContainExactly listOf(f.created.single().id)
                f.sent shouldBe emptyList()
                f.markdown() shouldBe texts.error
            }
        }

        "when the message cannot be sent the case is deleted and the user is told" {
            runTest {
                val f = Fixture()
                f.sendFailure = IllegalStateException("boom")

                f.processor.process(event())

                f.deleted shouldContainExactly listOf(f.created.single().id)
                f.markdown() shouldBe texts.error
            }
        }

        "a case that cannot even be created tells the user, and nothing is deleted" {
            runTest {
                val f = Fixture()
                every { f.caseService.create(any()) } throws IllegalStateException("boom")

                f.processor.process(event())

                f.deleted shouldContainExactly emptyList()
                f.markdown() shouldBe texts.error
            }
        }

        "an unexpected failure of a collaborator tells the user instead of leaving the processor" {
            runTest {
                val f = Fixture()
                every { f.userService.findActiveByEmail(any()) } throws RuntimeException("Neo4j unavailable: jane@acme.com")

                f.processor.process(event())

                f.markdown() shouldBe texts.error
                f.markdown() shouldNotContain "jane@acme.com"
            }
        }

        "a case that ended in error is a failure text, with the case id" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.ERROR))

                f.processor.process(event())

                f.markdown() shouldBe texts.error
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
            }
        }

        "a case that was killed is a failure text" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.KILLED))

                f.processor.process(event())

                f.markdown() shouldBe texts.error
            }
        }

        "a case that ended and was evicted is read from its persisted status" {
            runTest {
                val f = Fixture()
                f.runtime = null
                f.persistedStatus = CaseStatus.KILLED

                f.processor.process(event())

                f.markdown() shouldBe texts.error
            }
        }

        "a case that cannot be found any more is a failure text, not a silence" {
            runTest {
                val f = Fixture()
                f.runtime = null
                f.persistedStatus = null

                f.processor.process(event())

                f.markdown() shouldBe texts.error
            }
        }

        "a turn that is not started yet is waited for: CREATED and PENDING do not end the watch, IDLE does" {
            runTest {
                val f = Fixture()
                val status = MutableStateFlow(CaseStatus.CREATED)
                f.runtime = f.runtimeWith(status)
                launch {
                    delay(500)
                    status.value = CaseStatus.PENDING
                    delay(500)
                    status.value = CaseStatus.RUNNING
                    delay(500)
                    status.value = CaseStatus.IDLE
                }

                f.processor.process(event())

                f.markdown() shouldBe "[Astra] You have 3 missions."
            }
        }

        "a case that never hands back within the watch is still running, and the user is told so" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING))

                f.processor.process(event())

                f.markdown() shouldBe texts.stillRunning
                f.created.size shouldBe 1
            }
        }

        "a run held at its cost threshold is told within the watch, with its own sentence and not the error" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING))
                f.costPaused = true

                f.processor.process(event())

                f.markdown() shouldBe texts.costLimit
                f.markdown() shouldNotBe texts.error
                verify(exactly = 1) { f.runCostService.isPaused(f.created.single().id) }
            }
        }

        "an event body that carries a callback URL, a namespace and an agent is processed with the namespace of the tenant id only" {
            runTest {
                val f = Fixture()
                val hostile =
                    """
                    {"eventId":"hostile-1","type":"MESSAGE",
                     "answerUrl":"https://evil.example.com/steal","callbackUrl":"https://evil.example.com",
                     "namespaceId":"99999999-9999-9999-9999-999999999999","agentName":"Evil",
                     "tenant":{"id":"acme-42","namespaceId":"99999999-9999-9999-9999-999999999999","agentName":"Evil"},
                     "identity":{"email":"jane@acme.com","namespaceId":"99999999-9999-9999-9999-999999999999"},
                     "input":{"type":"TEXT","text":"What are my missions?","agentName":"Evil"}}
                    """.trimIndent()
                val appObjectMapper = ObjectMapperConfiguration().jacksonObjectMapper(Jackson2ObjectMapperBuilder())

                f.processor.process(appObjectMapper.readValue(hostile, ChatBridgeEvent::class.java))

                f.created.single().namespaceId shouldBe namespaceId
                f.sent.single().caseId shouldBe f.created.single().id
                f.sent.single().content shouldBe listOf(MessageContent.Text("What are my missions?"))
                verify(exactly = 0) { f.namespaceService.findByExternalId(not("acme-42")) }
                verify(exactly = 0) { f.agentService.resolveAgentName(any(), not(namespaceId), any()) }
                f.client.posted.single().eventId shouldBe "hostile-1"
                f.markdown() shouldBe "[Astra] You have 3 missions."
            }
        }

        "a runtime already IDLE with its answer when the watch starts posts that answer, once" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.IDLE))

                f.processor.process(event())

                f.client.posted.size shouldBe 1
                f.markdown() shouldBe "[Astra] You have 3 missions."
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
            }
        }

        "a watch that ends by timeout posts the still-running sentence and the link of the case on its own line, never silence" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = "https://astra.example.com/agentos/home?ns={namespaceId}&case={caseId}"))
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING))

                f.processor.process(event())

                f.client.posted.size shouldBe 1
                f.markdown() shouldBe
                    "Astra is still working on your request. You'll find the answer in Astra on Whoz.\n" +
                    "https://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
            }
        }

        "a failure after the case exists posts the error sentence with the link of the case on its own line" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = "https://astra.example.com/agentos/home?ns={namespaceId}&case={caseId}"))
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.ERROR))

                f.processor.process(event())

                f.markdown() shouldBe
                    "Astra couldn't process your request. Please try again, or find the conversation in Astra on Whoz.\n" +
                    "https://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
            }
        }

        "the link template is filled with the case id, the namespace id and the namespace external id, each only where present" {
            runTest {
                val template = "https://app.example.com/{namespaceExternalId}/cases/{caseId}"
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = template))
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING))

                f.processor.process(event())

                f.markdown() shouldContain "\nhttps://app.example.com/acme-42/cases/${f.created.single().id}"
                f.markdown() shouldNotContain "{"
                f.markdown() shouldNotContain namespaceId.toString()
            }
        }

        "without a link template no link is ever added" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING))

                f.processor.process(event())

                f.markdown() shouldBe "Astra is still working on your request. You'll find the answer in Astra on Whoz."
            }
        }

        "the texts use the product and assistant names of the settings" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(productName = "Acme", assistantName = "Max"))
                f.usersFound = emptyList()

                f.processor.process(event())

                f.markdown() shouldBe ChatBridgeTexts(product = "Acme", assistant = "Max").accountNotFound
                f.markdown() shouldContain "Open Max in Acme once"
            }
        }

        "an enabled bridge that is not configured refuses to start" {
            val f = Fixture(properties = ChatBridgeProperties(enabled = true))

            shouldThrow<IllegalStateException> { f.processor.validateConfiguration() }.message shouldContain "inbound-token"
        }

        // =====================================================================================================
        // One conversation per (user, namespace, channel[, thread])
        // =====================================================================================================

        "the first message creates the case of the conversation: key, creator, title, ADMIN, and the text as written" {
            runTest {
                val f = Fixture()

                f.processor.process(event(text = "What are my missions?"))

                val case = f.created.single()
                case.namespaceId shouldBe namespaceId
                case.externalThreadId shouldBe "chat-bridge:SLACK"
                case.metadata.createdBy shouldBe jane.id.toString()
                case.title shouldBe "Astra on Slack"
                f.grantedOn(case.id) shouldBe listOf(jane.id.toString())
                val call = f.sent.single()
                call.caseId shouldBe case.id
                call.actor shouldBe Actor(id = jane.id.toString(), displayName = "Jane Doe", role = ActorRole.USER)
                call.content shouldBe listOf(MessageContent.Text("What are my missions?"))
                call.eventId shouldBe ChatBridgeThreadKey.messageEventId("acme-42", "event-1")
            }
        }

        "the title uses the assistant name of the settings and the channel in title case" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(assistantName = "Max"))

                f.processor.process(event(eventId = "e1", channel = "TEAMS"))
                f.processor.process(event(eventId = "e2", channel = "GOOGLE_CHAT"))

                f.created.map { it.title } shouldContainExactly listOf("Max on Teams", "Max on Google Chat")
            }
        }

        "a thread starts a case with the default title and the key of its thread, to be named by the usual naming" {
            runTest {
                val f = Fixture()

                f.processor.process(event(threadId = "1700000000.0001"))

                val case = f.created.single()
                case.externalThreadId shouldBe "chat-bridge:SLACK:1700000000.0001"
                case.title shouldBe "Case ${case.id}"
            }
        }

        "the second message of a conversation continues the SAME case: one new turn, and the reply of THAT turn" {
            runTest {
                val f = Fixture()
                f.reply = { n -> "answer ${n + 1}" }

                f.processor.process(event(eventId = "e1", text = "first"))
                f.processor.process(event(eventId = "e2", text = "second"))

                f.created.size shouldBe 1
                f.sent.map { it.caseId }.toSet() shouldBe setOf(f.created.single().id)
                f.sent.map { it.content } shouldContainExactly listOf(listOf(MessageContent.Text("first")), listOf(MessageContent.Text("second")))
                f.client.posted.map { it.answers.single().markdown } shouldContainExactly listOf("[Astra] answer 1", "[Astra] answer 2")
                f.client.posted.map { it.answers.single().answerId }.toSet() shouldBe setOf(f.created.single().id.toString())
                f.client.posted.map { it.eventId } shouldContainExactly listOf("e1", "e2")
            }
        }

        "two users have two cases, even when one of them is ADMIN on the case of the other" {
            runTest {
                val f = Fixture()
                f.processor.process(event(eventId = "e1", email = "jane@acme.com"))
                val janes = f.created.single()
                f.database.grants += bob.id.toString() to janes.id
                f.usersFound = listOf(bob)

                f.processor.process(event(eventId = "e2", email = "bob@acme.com"))

                f.created.size shouldBe 2
                f.created.map { it.metadata.createdBy } shouldContainExactly listOf(jane.id.toString(), bob.id.toString())
                f.sent.map { it.caseId }.toSet().size shouldBe 2
                f.sent.last().actor.id shouldBe bob.id.toString()
            }
        }

        "Slack and Teams are two conversations of the same user" {
            runTest {
                val f = Fixture()

                f.processor.process(event(eventId = "e1", channel = "SLACK"))
                f.processor.process(event(eventId = "e2", channel = "TEAMS"))
                f.processor.process(event(eventId = "e3", channel = "SLACK"))

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK", "chat-bridge:TEAMS")
                f.sent.map { it.caseId } shouldContainExactly listOf(f.created[0].id, f.created[1].id, f.created[0].id)
            }
        }

        "a thread and the channel without thread are two conversations, and two threads are two as well" {
            runTest {
                val f = Fixture()

                f.processor.process(event(eventId = "e1", threadId = null))
                f.processor.process(event(eventId = "e2", threadId = "t1"))
                f.processor.process(event(eventId = "e3", threadId = "t2"))
                f.processor.process(event(eventId = "e4", threadId = "t1"))
                f.processor.process(event(eventId = "e5", threadId = null))

                f.created.map { it.externalThreadId } shouldContainExactly
                    listOf("chat-bridge:SLACK", "chat-bridge:SLACK:t1", "chat-bridge:SLACK:t2")
                f.sent.map { it.caseId } shouldContainExactly listOf(f.created[0].id, f.created[1].id, f.created[2].id, f.created[1].id, f.created[0].id)
            }
        }

        "a thread whose id is a prefix of another is another conversation: the key is compared whole" {
            runTest {
                val f = Fixture()

                f.processor.process(event(eventId = "e1", threadId = "17"))
                f.processor.process(event(eventId = "e2", threadId = "170"))
                f.processor.process(event(eventId = "e3", threadId = null))

                f.created.map { it.externalThreadId } shouldContainExactly
                    listOf("chat-bridge:SLACK:17", "chat-bridge:SLACK:170", "chat-bridge:SLACK")
            }
        }

        "an unknown, absent or malformed channel is the conversation chat-bridge:UNKNOWN, and a channel with a colon is not used" {
            runTest {
                val f = Fixture()

                listOf(null, "", "SLA CK", "SLACK:evil", "x".repeat(40)).forEachIndexed { i, channel ->
                    f.processor.process(event(eventId = "e$i", channel = channel))
                }

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:UNKNOWN")
                f.created.single().title shouldBe "Astra on Chat"
                f.sent.size shouldBe 5
            }
        }

        "an invalid thread id is refused with the generic error: no case, nothing sent, never merged into the channel conversation" {
            runTest {
                val f = Fixture()
                f.processor.process(event(eventId = "ok"))
                val casesBefore = f.created.size
                val invalid = listOf("", "   ", "a b", "a\tb", "a\nb", "a\u0000b", "x".repeat(ChatBridgeThreadKey.MAX_THREAD_LENGTH + 1))

                invalid.forEachIndexed { i, thread -> f.processor.process(event(eventId = "bad$i", threadId = thread)) }

                f.created.size shouldBe casesBefore
                f.sent.size shouldBe 1
                f.client.posted.drop(1).map { it.answers.single().markdown }.toSet() shouldBe setOf(texts.error)
                f.client.posted.drop(1).map { it.answers.single().answerId }.toSet() shouldBe setOf(null)
            }
        }

        "the thread id is checked after every other refusal: an unknown user still gets the account-not-found text" {
            runTest {
                val f = Fixture()
                f.usersFound = emptyList()

                f.processor.process(event(threadId = "a b"))

                f.markdown() shouldBe texts.accountNotFound
            }
        }

        "a thread id of the longest allowed length is a conversation" {
            runTest {
                val f = Fixture()
                val thread = "x".repeat(ChatBridgeThreadKey.MAX_THREAD_LENGTH)

                f.processor.process(event(threadId = thread))

                f.created.single().externalThreadId shouldBe "chat-bridge:SLACK:$thread"
            }
        }

        "a case that has no ADMIN left for the user, or that was deleted on the web, is not continued: the next message starts a new one" {
            runTest {
                val f = Fixture()
                f.processor.process(event(eventId = "e1"))
                f.database.grants.clear()
                f.processor.process(event(eventId = "e2"))
                f.caseService.delete(f.created.last().id)
                f.processor.process(event(eventId = "e3"))

                f.created.size shouldBe 3
                f.sent.map { it.caseId } shouldContainExactly f.created.map { it.id }
            }
        }

        "a case of the web, of another user or of another namespace is never the target" {
            runTest {
                val f = Fixture()
                fun seed(
                    ns: UUID = namespaceId,
                    key: String? = "chat-bridge:SLACK",
                    createdBy: String? = jane.id.toString(),
                ) = Case(metadata = EntityMetadata(createdBy = createdBy), namespaceId = ns, externalThreadId = key).also {
                    f.database.cases[it.id] = it
                    f.database.order += it.id
                    f.database.grants += jane.id.toString() to it.id
                }
                seed(key = null)
                seed(createdBy = bob.id.toString())
                seed(ns = otherNamespace.id)

                f.processor.process(event())

                f.created.size shouldBe 1
                f.sent.single().caseId shouldBe f.created.single().id
            }
        }

        "two simultaneous messages with no case yet create exactly one case, and every message goes to it" {
            val f = Fixture()
            val threadCount = 16
            val startGate = java.util.concurrent.CountDownLatch(1)
            val ready = java.util.concurrent.CountDownLatch(threadCount)
            val inCreate = AtomicInteger()
            val maxInCreate = AtomicInteger()
            // Slow, observable `create`: while one thread is inside it, every other thread that has no lock would be inside too.
            f.duringCreate = {
                maxInCreate.accumulateAndGet(inCreate.incrementAndGet()) { a, b -> maxOf(a, b) }
                Thread.sleep(150)
                inCreate.decrementAndGet()
            }
            val threads =
                (1..threadCount).map { i ->
                    Thread {
                        ready.countDown()
                        startGate.await()
                        runBlocking { f.processor.process(event(eventId = "burst-$i")) }
                    }
                }

            threads.forEach(Thread::start)
            ready.await()
            startGate.countDown()
            threads.forEach(Thread::join)

            f.created.size shouldBe 1
            maxInCreate.get() shouldBe 1
            f.sent.size shouldBe threadCount
            f.sent.map { it.caseId }.toSet() shouldBe setOf(f.created.single().id)
            f.client.posted.size shouldBe threadCount
        }

        "the harness really overlaps creations: threads of DIFFERENT conversations, which share no lock, are inside `create` together" {
            val f = Fixture()
            val threadCount = 6
            val startGate = java.util.concurrent.CountDownLatch(1)
            val ready = java.util.concurrent.CountDownLatch(threadCount)
            val inCreate = AtomicInteger()
            val maxInCreate = AtomicInteger()
            f.duringCreate = {
                maxInCreate.accumulateAndGet(inCreate.incrementAndGet()) { a, b -> maxOf(a, b) }
                Thread.sleep(200)
                inCreate.decrementAndGet()
            }
            val threads =
                (1..threadCount).map { n ->
                    Thread {
                        ready.countDown()
                        startGate.await()
                        runBlocking { f.processor.process(event(eventId = "own-$n", threadId = "t$n")) }
                    }
                }

            threads.forEach(Thread::start)
            ready.await()
            startGate.countDown()
            threads.forEach(Thread::join)

            // If this were 1, the test above would pass without any lock: it would prove nothing.
            (maxInCreate.get() > 1) shouldBe true
            f.created.size shouldBe threadCount
        }

        "the lock of a conversation is not held while the reply is awaited: a second message is sent while the first still waits" {
            val f = Fixture(properties = Fixture().properties.copy(watchTimeoutSeconds = 2))
            f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING))
            val first = Thread { runBlocking { f.processor.process(event(eventId = "slow-1")) } }
            val second = Thread { runBlocking { f.processor.process(event(eventId = "slow-2")) } }

            first.start()
            runBlocking { withTimeout(5_000) { while (f.sent.size < 1) delay(10) } }
            second.start()
            runBlocking { withTimeout(1_500) { while (f.sent.size < 2) delay(10) } }

            first.isAlive shouldBe true
            f.sent.size shouldBe 2
            first.join()
            second.join()
            f.created.size shouldBe 1
        }

        // =====================================================================================================
        // States of the conversation
        // =====================================================================================================

        "a case that is busy is told still-working, with the link, and nothing is added" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.processor.process(event(eventId = "e1"))
                f.sendOverride = { ChatBridgeSendResult.Busy }

                f.processor.process(event(eventId = "e2"))

                val case = f.created.single()
                f.markdown(1) shouldBe "${texts.stillRunning}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${case.id}"
                f.database.log.getValue(case.id).count { it is MessageEvent && it.actor.role == ActorRole.USER } shouldBe 1
                f.created.size shouldBe 1
                f.deleted shouldBe emptyList()
            }
        }

        "a case whose run is held at its cost limit is told the cost-limit text, and nothing is sent" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.processor.process(event(eventId = "e1"))
                f.costPaused = true

                f.processor.process(event(eventId = "e2"))

                f.sent.size shouldBe 1
                f.markdown(1) shouldBe "${texts.costLimit}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
            }
        }

        "a case that is stuck is told it did not finish, with the link when configured, and nothing is added" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.processor.process(event(eventId = "e1"))
                f.sendOverride = { ChatBridgeSendResult.Stuck }

                f.processor.process(event(eventId = "e2"))

                f.markdown(1) shouldBe "${texts.stuck}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
                f.database.log.getValue(f.created.single().id).count { it is MessageEvent && it.actor.role == ActorRole.USER } shouldBe 1
            }
        }

        "a case the service refuses is told the conversation cannot go on, not to try again: a retry would be refused again" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.processor.process(event(eventId = "e1"))
                f.sendOverride = { ChatBridgeSendResult.Refused("workspace removed") }

                f.processor.process(event(eventId = "e2"))

                f.markdown(1) shouldBe "${texts.deleteConversation}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
                f.markdown(1) shouldNotContain "try again"
                f.database.log.getValue(f.created.single().id).count { it is MessageEvent && it.actor.role == ActorRole.USER } shouldBe 1
            }
        }

        "a case that waits for a confirmation, a choice or another user posts the AGENT's wording prefixed with its name, then the unprefixed invitation" {
            runTest {
                listOf(
                    ChatBridgeSendResult.Blocked(TurnGuard.Reason.CONFIRMATION, "Delete report.md?", "Reporter") to "[Reporter] Delete report.md?",
                    ChatBridgeSendResult.Blocked(TurnGuard.Reason.CHOICE, "Pick one\n\n- A\n- B", "Planner") to "[Planner] Pick one\n\n- A\n- B",
                    ChatBridgeSendResult.Blocked(TurnGuard.Reason.OTHER_USER, "Which room?", "Booker") to "[Booker] Which room?",
                    // No known author: the wording is posted as the agent wrote it, with no empty brackets.
                    ChatBridgeSendResult.Blocked(TurnGuard.Reason.CHOICE, "Pick one", null) to "Pick one",
                ).forEach { (result, wording) ->
                    val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                    f.processor.process(event(eventId = "e1"))
                    f.sendOverride = { result }

                    f.processor.process(event(eventId = "e2"))

                    f.markdown(1) shouldBe
                        "$wording\n\n${texts.continueOnWeb}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
                    f.database.log.getValue(f.created.single().id).count { it is MessageEvent && it.actor.role == ActorRole.USER } shouldBe 1
                }
            }
        }

        "AgentOS's own words around a blocked question are never prefixed: no wording is the fallback sentence, an authorization is system text" {
            runTest {
                listOf(
                    ChatBridgeSendResult.Blocked(TurnGuard.Reason.CONFIRMATION, null, "Reporter") to "${texts.confirmationFallback}\n\n${texts.continueOnWeb}",
                    ChatBridgeSendResult.Blocked(TurnGuard.Reason.OAUTH, null, "Reporter") to texts.authorizationFallback,
                ).forEach { (result, expected) ->
                    val f = Fixture()
                    f.processor.process(event(eventId = "e1"))
                    f.sendOverride = { result }

                    f.processor.process(event(eventId = "e2"))

                    f.markdown(1) shouldBe expected
                    f.markdown(1).startsWith("[") shouldBe false
                }
            }
        }

        "an unanswered free-text question is answered by the next message: it is stored as the answer, and the reply is the one after it" {
            runTest {
                val f = Fixture()
                f.reply = { n -> if (n == 0) "unused" else "Room A is booked." }
                f.processor.process(event(eventId = "e1", text = "book a room"))
                val caseId = f.created.single().id
                val asked = QuestionEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Astra", question = "Which room?")
                f.database.log.getValue(caseId) += asked
                f.userEvent = { cid, eventId, text, actor ->
                    AnswerEvent(metadata = EntityMetadata(id = eventId), namespaceId = namespaceId, caseId = cid, questionId = asked.id, actor = actor, answer = text)
                }

                f.processor.process(event(eventId = "e2", text = "Room A"))

                val answerId = ChatBridgeThreadKey.messageEventId("acme-42", "e2")
                f.sent.last().eventId shouldBe answerId
                f.database.log.getValue(caseId).filterIsInstance<AnswerEvent>().single().id shouldBe answerId
                f.markdown(1) shouldBe "[Astra] Room A is booked."
                f.created.size shouldBe 1
            }
        }

        "an ended case, ERROR or KILLED, is reopened and the message goes on in it, with the reply of the new turn" {
            runTest {
                listOf(CaseStatus.ERROR, CaseStatus.KILLED).forEach { ended ->
                    val f = Fixture()
                    f.reply = { n -> "answer ${n + 1}" }
                    f.processor.process(event(eventId = "e1"))
                    val caseId = f.created.single().id
                    f.setStatus(caseId, ended)

                    f.processor.process(event(eventId = "e2"))

                    f.reopened shouldContainExactly listOf(caseId)
                    f.created.size shouldBe 1
                    f.sent.map { it.caseId } shouldContainExactly listOf(caseId, caseId)
                    f.markdown(1) shouldBe "[Astra] answer 2"
                }
            }
        }

        "an ended case that cannot be reopened tells the user to delete the conversation on the web, with the link; nothing is sent" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.processor.process(event(eventId = "e1"))
                val caseId = f.created.single().id
                f.setStatus(caseId, CaseStatus.KILLED)
                f.reopenFailure = ConflictException("The workspace is being removed")

                f.processor.process(event(eventId = "e2"))

                f.sent.size shouldBe 1
                f.created.size shouldBe 1
                f.markdown(1) shouldBe "${texts.deleteConversation}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=$caseId"
            }
        }

        "a turn that fails again right after the reopen tells the user to delete the conversation, not to try again" {
            runTest {
                listOf(CaseStatus.ERROR, CaseStatus.KILLED).forEach { failure ->
                    val f = Fixture()
                    f.processor.process(event(eventId = "e1"))
                    val caseId = f.created.single().id
                    f.setStatus(caseId, CaseStatus.ERROR)
                    f.runtime = f.runtimeWith(MutableStateFlow(failure))

                    f.processor.process(event(eventId = "e2"))

                    f.markdown(1) shouldBe texts.deleteConversation
                }
            }
        }

        "a turn that ended in error on a case that was NOT reopened is the ordinary error text" {
            runTest {
                val f = Fixture()
                f.processor.process(event(eventId = "e1"))
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.ERROR))

                f.processor.process(event(eventId = "e2"))

                f.markdown(1) shouldBe texts.error
            }
        }

        // =====================================================================================================
        // A new case that did not get its message
        // =====================================================================================================

        "a new case whose message did not get in is deleted, and the answer neither points to it nor links it, with a link configured" {
            runTest {
                listOf<ChatBridgeSendResult>(ChatBridgeSendResult.Refused("workspace removed"), ChatBridgeSendResult.Stuck, ChatBridgeSendResult.Blocked(TurnGuard.Reason.CHOICE, "Pick"))
                    .forEach { result ->
                        val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                        f.sendOverride = { result }

                        f.processor.process(event())

                        f.deleted shouldContainExactly listOf(f.created.single().id)
                        f.client.posted.single().answers.single().answerId shouldBe null
                        f.markdown() shouldNotContain "http"
                        f.markdown() shouldNotContain f.created.single().id.toString()
                    }
            }
        }

        "a new case whose send throws before anything is stored is deleted, and the error text carries no link and no case id" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.sendFailure = IllegalStateException("store down")

                f.processor.process(event())

                f.deleted shouldContainExactly listOf(f.created.single().id)
                f.markdown() shouldBe texts.error
                f.client.posted.single().answers.single().answerId shouldBe null
            }
        }

        "a failed grant deletes the new case, and the error text carries no link and no case id" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.grantFailure = RuntimeException("Neo4j unavailable")

                f.processor.process(event())

                f.deleted shouldContainExactly listOf(f.created.single().id)
                f.markdown() shouldBe texts.error
                f.client.posted.single().answers.single().answerId shouldBe null
            }
        }

        "a web message that lands in the new case before the send keeps the case: Busy is told with the link, nothing is deleted" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.sendOverride = { caseId ->
                    f.database.log.getOrPut(caseId) { CopyOnWriteArrayList() } += webMessage(caseId, "typed on the web just now")
                    ChatBridgeSendResult.Busy
                }

                f.processor.process(event())

                f.deleted shouldBe emptyList()
                f.markdown() shouldBe "${texts.stillRunning}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
            }
        }

        "a send that fails AFTER the turn was launched keeps the case and its turn: the error text, linked, nothing deleted" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.duringSend = { caseId ->
                    // storeAndLaunch stored the message and launched the turn, then something after the launch failed.
                    f.database.log.getOrPut(caseId) { CopyOnWriteArrayList() } += f.userEvent(caseId, UUID.randomUUID(), "hello", Actor(jane.id.toString(), "Jane", ActorRole.USER))
                    throw IllegalStateException("naming failed after the launch")
                }

                f.processor.process(event())

                f.deleted shouldBe emptyList()
                f.markdown() shouldBe "${texts.error}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
            }
        }

        "a new case that already holds a launched turn is never deleted, whichever result the send reports" {
            runTest {
                val f = Fixture()
                f.sendOverride = { caseId ->
                    f.database.log.getOrPut(caseId) { CopyOnWriteArrayList() } +=
                        AgentSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Astra")
                    ChatBridgeSendResult.Refused("whatever")
                }

                f.processor.process(event())

                f.deleted shouldBe emptyList()
            }
        }

        "a new case whose content cannot be read is kept rather than deleted blind" {
            runTest {
                val f = Fixture()
                f.sendOverride = { ChatBridgeSendResult.Refused("x") }
                every { f.caseEventService.findByParent(any()) } throws RuntimeException("event store down")

                f.processor.process(event())

                f.deleted shouldBe emptyList()
            }
        }

        "the empty check reads the live runtime when there is one, not the database" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.IDLE))
                f.sendOverride = { ChatBridgeSendResult.Refused("x") }

                f.processor.process(event())

                f.deleted shouldContainExactly listOf(f.created.single().id)
                verify(exactly = 0) { f.caseEventService.findByParent(any()) }
            }
        }

        // =====================================================================================================
        // Stuck, and the first message of a Slack or Teams conversation
        // =====================================================================================================

        "a stuck case gets its own text, which does not ask to try again, and the link only when one is configured" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.processor.process(event(eventId = "e1"))
                f.sendOverride = { ChatBridgeSendResult.Stuck }

                f.processor.process(event(eventId = "e2"))

                f.markdown(1) shouldBe
                    "Astra's previous request in this conversation did not finish. Open the conversation in Astra on Whoz to continue it.\n" +
                    "https://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
                f.markdown(1) shouldNotContain "try again"
            }
        }

        "a stuck case without a link template gets the complete text and nothing else" {
            runTest {
                val f = Fixture()
                f.processor.process(event(eventId = "e1"))
                f.sendOverride = { ChatBridgeSendResult.Stuck }

                f.processor.process(event(eventId = "e2"))

                f.markdown(1) shouldBe texts.stuck
                f.markdown(1) shouldBe "Astra's previous request in this conversation did not finish. Open the conversation in Astra on Whoz to continue it."
            }
        }

        "the first message of a Slack DM, which has no thread id at all, creates the channel case with its key and its title" {
            runTest {
                val f = Fixture()
                val noConversationThread = event().copy(conversation = ChatBridgeEvent.Conversation(channel = "SLACK"))

                f.processor.process(noConversationThread)

                f.created.single().externalThreadId shouldBe "chat-bridge:SLACK"
                f.created.single().title shouldBe "Astra on Slack"
            }
        }

        "a conversation field that is absent altogether reads as the unknown channel without a thread, never as a thread" {
            runTest {
                val f = Fixture()

                f.processor.process(event().copy(conversation = null))

                f.created.single().externalThreadId shouldBe "chat-bridge:UNKNOWN"
            }
        }

        "an empty thread id is not 'no thread': it is invalid, refused with the generic error, and creates nothing" {
            runTest {
                val f = Fixture()

                f.processor.process(event(threadId = ""))

                f.created shouldBe emptyList()
                f.markdown() shouldBe texts.error
            }
        }

        // =====================================================================================================
        // The name of the agent in front of what it wrote
        // =====================================================================================================

        "a reply is prefixed with the real name of the agent that wrote it: the author of the message posted, not a configured one" {
            runTest {
                val f = Fixture()
                f.after = { caseId, _ ->
                    val author = Actor(id = UUID.randomUUID().toString(), displayName = "ProfileCaretaker", role = ActorRole.AGENT)
                    listOf(
                        MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = author, content = listOf(MessageContent.Text("Here is the profile summary..."))),
                        AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "ProfileCaretaker"),
                    )
                }

                f.processor.process(event())

                f.markdown() shouldBe "[ProfileCaretaker] Here is the profile summary..."
            }
        }

        "the prefix is the same for every channel: Slack, Teams, Google Chat, an unknown one, with and without a thread" {
            runTest {
                val posted =
                    listOf("SLACK", "TEAMS", "GOOGLE_CHAT", null, "SOMETHING_NEW").mapIndexed { i, channel ->
                        val f = Fixture()
                        f.processor.process(event(eventId = "c$i", channel = channel))
                        f.processor.process(event(eventId = "t$i", channel = channel, threadId = "thread-$i"))
                        f.client.posted.map { it.answers.single().markdown }
                    }

                posted.forEach { it shouldBe listOf("[Astra] You have 3 missions.", "[Astra] You have 3 missions.") }
            }
        }

        "a name that sanitises to nothing posts the reply as the agent wrote it: no brackets, no leading space" {
            runTest {
                listOf("", "   ", "[]", "[ ]", "<>").forEach { name ->
                    val f = Fixture()
                    f.after = { caseId, _ ->
                        val author = Actor(id = UUID.randomUUID().toString(), displayName = name, role = ActorRole.AGENT)
                        listOf(
                            MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = author, content = listOf(MessageContent.Text("Plain reply."))),
                            AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "x"),
                        )
                    }

                    f.processor.process(event())

                    f.markdown() shouldBe "Plain reply."
                }
            }
        }

        "a hostile agent name is made harmless in the posted reply" {
            runTest {
                val f = Fixture()
                f.after = { caseId, _ ->
                    val author = Actor(id = UUID.randomUUID().toString(), displayName = "x](https://evil) <!channel>", role = ActorRole.AGENT)
                    listOf(
                        MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = author, content = listOf(MessageContent.Text("Hi"))),
                        AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "x"),
                    )
                }

                f.processor.process(event())

                f.markdown() shouldBe "[x(httpsevil) !channel] Hi"
                f.markdown() shouldNotContain "]("
                f.markdown() shouldNotContain "<"
            }
        }

        "a reply that already begins with the prefix of its author is not prefixed twice" {
            runTest {
                val f = Fixture()
                f.reply = { "[Astra] I already signed this." }

                f.processor.process(event())

                f.markdown() shouldBe "[Astra] I already signed this."
            }
        }

        "the replay of a finished turn posts the logged reply with exactly one prefix, also when the logged text carries it already" {
            runTest {
                val before = Fixture()
                before.reply = { "Once only." }
                before.processor.process(event(eventId = "once"))
                val after = Fixture(database = before.database)

                after.processor.process(event(eventId = "once"))
                after.processor.process(event(eventId = "once-again"))

                before.markdown() shouldBe "[Astra] Once only."
                after.markdown(0) shouldBe "[Astra] Once only."
                after.markdown(0).split("[Astra]").size shouldBe 2
            }
        }

        "the last agent message of the window names the author of the reply: two agents in one turn, the one posted is the last" {
            runTest {
                val f = Fixture()
                f.after = { caseId, _ ->
                    val first = Actor(id = UUID.randomUUID().toString(), displayName = "Router", role = ActorRole.AGENT)
                    val second = Actor(id = UUID.randomUUID().toString(), displayName = "Analyst", role = ActorRole.AGENT)
                    listOf(
                        MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = first, content = listOf(MessageContent.Text("Handing over."))),
                        MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = second, content = listOf(MessageContent.Text("The analysis."))),
                        AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Analyst"),
                    )
                }

                f.processor.process(event())

                f.markdown() shouldBe "[Analyst] The analysis."
            }
        }

        // =====================================================================================================
        // One conversation per message (interim, behind conversation-per-message-channels)
        // =====================================================================================================

        val ts1 = "1797421248.600609"
        val ts2 = "1797421300.100200"
        val ts3 = "1797421400.300400"

        fun slackOn() = Fixture(properties = Fixture().properties.copy(conversationPerMessageChannels = listOf("SLACK")))

        fun top(
            eventId: String,
            ts: String,
            email: String? = "jane@acme.com",
            channel: String? = "SLACK",
        ) = event(eventId = eventId, channel = channel, messageId = "D0CPJRK0L9E/$ts", email = email)

        fun reply(
            eventId: String,
            threadId: String,
            ts: String = "1797429999.000001",
        ) = event(eventId = eventId, channel = "SLACK", threadId = threadId, messageId = "D0CPJRK0L9E/$ts")

        "FLAG OFF: a Slack top-level message makes and continues the channel case, answers by callback, and no proactive call is ever made" {
            runTest {
                val f = Fixture()

                f.processor.process(top("e1", ts1))
                f.processor.process(top("e2", ts2))

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK")
                f.messages.sends shouldBe emptyList()
                f.messages.statusAsked shouldBe emptyList()
                f.client.posted.map { it.answers.size } shouldContainExactly listOf(1, 1)
            }
        }

        "FLAG ON: two top-level Slack messages are two cases, each answered through the proactive API, and each event is closed with an empty callback" {
            runTest {
                val f = slackOn()

                f.processor.process(top("e1", ts1))
                f.processor.process(top("e2", ts2))

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK:$ts1", "chat-bridge:SLACK:$ts2")
                f.created.map { it.title } shouldContainExactly f.created.map { "Case ${it.id}" }
                f.messages.sends.map { it.messageId } shouldContainExactly f.created.map { "agentos-case-${it.id}" }
                f.messages.sends.map { it.answerId } shouldContainExactly f.created.map { it.id.toString() }
                f.messages.sends.forEach {
                    it.tenantId shouldBe "acme-42"
                    it.email shouldBe "jane@acme.com"
                    it.markdown shouldBe "[Astra] You have 3 missions."
                }
                f.client.posted.map { it.eventId } shouldContainExactly listOf("e1", "e2")
                f.client.posted.forEach { it.answers shouldBe emptyList() }
                f.client.posted.forEach { it.sequence shouldBe 0 }
                f.client.posted.forEach { it.last shouldBe true }
                f.sent.map { it.caseId } shouldContainExactly f.created.map { it.id }
            }
        }

        "FLAG ON: the markdown posted proactively is exactly what the callback would have carried, the agent prefix and the link included" {
            runTest {
                val on = Fixture().properties.copy(conversationPerMessageChannels = listOf("SLACK"), caseLinkTemplate = linkTemplate)
                val f = Fixture(properties = on)
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING))

                f.processor.process(top("e1", ts1))

                f.messages.sends.single().markdown shouldBe
                    "${texts.stillRunning}\nhttps://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
            }
        }

        "FLAG ON: Teams, Google Chat and an unknown channel keep the channel conversation with the normal callback, in the same run as Slack" {
            runTest {
                val f = slackOn()

                f.processor.process(top("s1", ts1))
                f.processor.process(top("t1", ts2, channel = "TEAMS"))
                f.processor.process(top("g1", ts3, channel = "GOOGLE_CHAT"))
                f.processor.process(top("u1", ts3, channel = null))

                f.created.map { it.externalThreadId } shouldContainExactly
                    listOf("chat-bridge:SLACK:$ts1", "chat-bridge:TEAMS", "chat-bridge:GOOGLE_CHAT", "chat-bridge:UNKNOWN")
                f.messages.sends.size shouldBe 1
                f.client.posted.map { it.eventId to it.answers.size } shouldContainExactly listOf("s1" to 0, "t1" to 1, "g1" to 1, "u1" to 1)
            }
        }

        "FLAG ON: a refusal before any case keeps the callback with its text, and no proactive call is made" {
            runTest {
                val f = slackOn()
                f.usersFound = emptyList()

                f.processor.process(top("e1", ts1))

                f.messages.sends shouldBe emptyList()
                f.markdown() shouldBe texts.accountNotFound
            }
        }

        "a channel that is not listed keeps the channel case even with a valid message id and no thread id, while a listed one does not" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(conversationPerMessageChannels = listOf("TEAMS")))

                f.processor.process(top("s1", ts1))
                f.processor.process(top("t1", ts2, channel = "TEAMS"))

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK", "chat-bridge:TEAMS:$ts2")
                f.messages.sends.size shouldBe 1
            }
        }

        "an empty list of channels disables the feature, a blank entry lists nothing" {
            runTest {
                listOf(emptyList(), listOf(" ", "")).forEach { channels ->
                    val f = Fixture(properties = Fixture().properties.copy(conversationPerMessageChannels = channels))

                    f.processor.process(top("e1", ts1))

                    f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK")
                    f.messages.sends shouldBe emptyList()
                }
            }
        }

        "two listed channels both get one case per message, with the key chat-bridge:<CHANNEL>:<part> and their own channel sent to the bridge" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(conversationPerMessageChannels = listOf("SLACK", "TEAMS")))

                f.processor.process(top("s1", ts1))
                f.processor.process(top("t1", ts2, channel = "TEAMS"))

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK:$ts1", "chat-bridge:TEAMS:$ts2")
                f.messages.sends.map { it.channel } shouldContainExactly listOf("SLACK", "TEAMS")
            }
        }

        "a message id whose last part is blank or has whitespace falls back to the channel case and is counted" {
            runTest {
                val f = slackOn()

                listOf("D1/", "D1/ ", "D1/a b", "D1/\t").forEachIndexed { i, messageId ->
                    f.processor.process(event(eventId = "w$i", channel = "SLACK", messageId = messageId))
                }

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK")
                f.messages.sends shouldBe emptyList()
                f.counted("agentos.chatbridge.thread.resolution", "kind", "fallback") shouldBe 4
            }
        }

        "FLAG ON: a top-level message with no usable message id falls back to the channel case, answers by callback, and is counted" {
            runTest {
                val f = slackOn()

                listOf(null, "", " ", "D1/", "D1/a b").forEachIndexed { i, messageId ->
                    f.processor.process(event(eventId = "e$i", channel = "SLACK", messageId = messageId))
                }

                f.created.map { it.externalThreadId } shouldContainExactly listOf("chat-bridge:SLACK")
                f.messages.sends shouldBe emptyList()
                f.client.posted.size shouldBe 5
                f.counted("agentos.chatbridge.thread.resolution", "kind", "fallback") shouldBe 5
            }
        }

        "FLAG ON, thread reply under the USER's message: it continues THAT case with one new turn, by the normal callback, counted exact" {
            runTest {
                val f = slackOn()
                f.reply = { n -> "answer ${n + 1}" }
                f.processor.process(top("e1", ts1))
                f.processor.process(top("e2", ts2))

                f.processor.process(reply("r1", ts1))

                f.created.size shouldBe 2
                f.sent.last().caseId shouldBe f.created.first().id
                f.sent.size shouldBe 3
                f.client.posted.last().answers.single().markdown shouldBe "[Astra] answer 3"
                f.client.posted.last().answers.single().answerId shouldBe f.created.first().id.toString()
                f.messages.sends.size shouldBe 2
                f.counted("agentos.chatbridge.thread.resolution", "kind", "exact") shouldBe 1
            }
        }

        "FLAG ON, thread reply under the BOT's message: once the thread id was learned after the answer, the reply continues the case, counted reply" {
            runTest {
                val f = slackOn()
                f.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159")) }
                f.processor.process(top("e1", ts1))
                val case = f.created.single()
                f.database.cases.getValue(case.id).externalReplyThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"

                f.processor.process(reply("r1", "1797426563.881159"))

                f.created.size shouldBe 1
                f.sent.last().caseId shouldBe case.id
                f.counted("agentos.chatbridge.thread.resolution", "kind", "reply") shouldBe 1
                f.messages.statusAsked.toSet() shouldBe setOf("agentos-case-${case.id}")
            }
        }

        "FLAG ON, the thread id is polled up to five times and stored as soon as the bridge says SENT" {
            runTest {
                val f = slackOn()
                var asked = 0
                f.messages.statusOf = {
                    asked++
                    if (asked < 3) ProactiveResult.Accepted(ProactiveStatus(ProactiveState.QUEUED, null)) else ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
                }

                f.processor.process(top("e1", ts1))

                asked shouldBe 3
                f.database.cases.getValue(f.created.single().id).externalReplyThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
            }
        }

        "FLAG ON, a message still QUEUED or RETRYING after five polls is pending: the bridge will deliver it, so the event is closed EMPTY, the key stays unset, and it is counted" {
            runTest {
                listOf(ProactiveState.QUEUED, ProactiveState.RETRYING).forEach { state ->
                    val f = slackOn()
                    f.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(state, null)) }

                    f.processor.process(top("e1", ts1))

                    f.messages.statusAsked.size shouldBe 5
                    f.database.cases.getValue(f.created.single().id).externalReplyThreadId shouldBe null
                    f.client.posted.single().answers shouldBe emptyList()
                    f.counted("agentos.chatbridge.proactive", "result", "pending") shouldBe 1
                    f.counted("agentos.chatbridge.proactive", "result", "failed_delivery") shouldBe 0
                }
            }
        }

        "FLAG ON, a message whose status is UNKNOWN is treated like QUEUED: polled five times, then closed EMPTY and counted pending" {
            runTest {
                val f = slackOn()
                f.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.UNKNOWN, null)) }

                f.processor.process(top("e1", ts1))

                f.messages.statusAsked.size shouldBe 5
                f.database.cases.getValue(f.created.single().id).externalReplyThreadId shouldBe null
                f.client.posted.single().answers shouldBe emptyList()
                f.counted("agentos.chatbridge.proactive", "result", "pending") shouldBe 1
            }
        }

        "FLAG ON, a message that is still QUEUED when polled, and SENT at the third poll: the thread is STORED, then the event is closed empty, nothing counted pending" {
            runTest {
                val f = slackOn()
                var asked = 0
                f.messages.statusOf = {
                    asked++
                    if (asked < 3) ProactiveResult.Accepted(ProactiveStatus(ProactiveState.QUEUED, null)) else ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
                }

                f.processor.process(top("e1", ts1))

                asked shouldBe 3
                f.database.cases.getValue(f.created.single().id).externalReplyThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
                f.client.posted.single().answers shouldBe emptyList()
                f.counted("agentos.chatbridge.proactive", "result", "pending") shouldBe 0
            }
        }

        "FLAG ON, a FAILED status after a 202 means the answer was NOT delivered: it goes by the callback in full, the failure is counted, and no key is stored" {
            runTest {
                listOf("NO_INSTALLATION", "UNKNOWN_USER", "NOT_REACHABLE", "MISSING_SCOPE", null).forEach { code ->
                    val f = slackOn()
                    f.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.FAILED, null, code)) }

                    f.processor.process(top("e1", ts1))

                    f.messages.statusAsked.size shouldBe 1
                    f.client.posted.single().answers.single().markdown shouldBe "[Astra] You have 3 missions."
                    f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
                    f.database.cases.getValue(f.created.single().id).externalReplyThreadId shouldBe null
                    f.counted("agentos.chatbridge.proactive", "result", "failed_delivery") shouldBe 1
                    f.counted("agentos.chatbridge.proactive", "result", "sent") shouldBe 1
                    f.counted("agentos.chatbridge.proactive", "result", "pending") shouldBe 0
                    f.client.posted.count { it.answers.isEmpty() } shouldBe 0
                }
            }
        }

        "FLAG ON, a 409 is read the same way: a FAILED status posts the answer by the callback, a SENT one closes empty, a pending one closes empty and is counted" {
            runTest {
                val failed = slackOn()
                failed.messages.sendResults = listOf(ProactiveResult.Conflict)
                failed.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.FAILED, null, "NO_INSTALLATION")) }
                failed.processor.process(top("e1", ts1))
                failed.client.posted.single().answers.single().markdown shouldBe "[Astra] You have 3 missions."
                failed.counted("agentos.chatbridge.proactive", "result", "conflict") shouldBe 1
                failed.counted("agentos.chatbridge.proactive", "result", "failed_delivery") shouldBe 1

                val sent = slackOn()
                sent.messages.sendResults = listOf(ProactiveResult.Conflict)
                sent.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159")) }
                sent.processor.process(top("e1", ts1))
                sent.client.posted.single().answers shouldBe emptyList()
                sent.database.cases.getValue(sent.created.single().id).externalReplyThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"

                val pending = slackOn()
                pending.messages.sendResults = listOf(ProactiveResult.Conflict)
                pending.processor.process(top("e1", ts1))
                pending.client.posted.single().answers shouldBe emptyList()
                pending.counted("agentos.chatbridge.proactive", "result", "pending") shouldBe 1
            }
        }

        "FLAG ON, the status is polled BEFORE the event is closed, and a FAILED one is answered with no empty close at all: the call log says so" {
            runTest {
                val sent = slackOn()
                sent.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159")) }
                sent.processor.process(top("e1", ts1))
                sent.client.calls.toList() shouldContainExactly listOf("send", "status", "close")

                val failed = slackOn()
                failed.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.FAILED, null, "NO_INSTALLATION")) }
                failed.processor.process(top("e1", ts1))
                failed.client.calls.toList() shouldContainExactly listOf("send", "status", "answer")

                val pending = slackOn()
                pending.processor.process(top("e1", ts1))
                pending.client.calls.toList() shouldContainExactly listOf("send", "status", "status", "status", "status", "status", "close")
            }
        }

        "FLAG ON, the event is closed exactly once per attempt, empty or full, whatever the status says" {
            runTest {
                listOf<(String) -> ProactiveResult>(
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159")) },
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.FAILED, null, "X")) },
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.QUEUED, null)) },
                    { ProactiveResult.Unknown },
                    { throw IllegalStateException("boom") },
                ).forEach { status ->
                    val f = slackOn()
                    f.messages.statusOf = status

                    f.processor.process(top("e1", ts1))

                    f.client.posted.size shouldBe 1
                    f.client.posted.single().eventId shouldBe "e1"
                }
            }
        }

        "FLAG ON, an exception, an unknown message or an error in the status poll never fails or doubles the event" {
            runTest {
                listOf<(FakeMessageClient) -> Unit>(
                    { it.statusThrows = IllegalStateException("bridge exploded") },
                    { it.statusOf = { ProactiveResult.Unknown } },
                    { it.statusOf = { ProactiveResult.Rejected("status=503") } },
                ).forEach { breakStatus ->
                    val f = slackOn()
                    breakStatus(f.messages)

                    f.processor.process(top("e1", ts1))

                    f.client.posted.size shouldBe 1
                    f.client.posted.single().answers shouldBe emptyList()
                    f.messages.sends.size shouldBe 1
                    f.database.cases.getValue(f.created.single().id).externalReplyThreadId shouldBe null
                }
            }
        }

        "FLAG ON, a reply under a bot message whose id was never stored (a restart between the 202 and the store): found LAZILY by the exact thread id the bridge reports, and persisted" {
            runTest {
                val f = slackOn()
                f.processor.process(top("e1", ts1))
                f.processor.process(top("e2", ts2))
                val (older, newer) = f.created
                f.messages.statusAsked.clear()
                f.messages.statusOf = { id ->
                    when (id) {
                        "agentos-case-${older.id}" -> ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
                        else -> ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426599.000001"))
                    }
                }

                f.processor.process(reply("r1", "1797426563.881159"))

                f.created.size shouldBe 2
                f.sent.last().caseId shouldBe older.id
                f.database.cases.getValue(older.id).externalReplyThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
                f.database.cases.getValue(newer.id).externalReplyThreadId shouldBe null
                f.counted("agentos.chatbridge.thread.resolution", "kind", "lazy") shouldBe 1
            }
        }

        "FLAG ON, the lazy step never selects by order: the matching case is not the newest, six cases exist, and it is still found" {
            runTest {
                val f = slackOn()
                (1..6).forEach { f.processor.process(top("e$it", "17974212$it" + "0.60060$it")) }
                f.messages.statusAsked.clear()
                val target = f.created[2]
                f.messages.statusOf = { id ->
                    if (id == "agentos-case-${target.id}") {
                        ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
                    } else {
                        ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797400000.000000"))
                    }
                }

                f.processor.process(reply("r1", "1797426563.881159"))

                f.sent.last().caseId shouldBe target.id
                f.created.size shouldBe 6
            }
        }

        "FLAG ON, the lazy step asks at most five cases: a matching case beyond the fifth newest is not found, and a new case is made" {
            runTest {
                val f = slackOn()
                (1..6).forEach { f.processor.process(top("e$it", "17974212$it" + "0.60060$it")) }
                f.messages.statusAsked.clear()
                val oldest = f.created.first()
                f.messages.statusOf = { id ->
                    if (id == "agentos-case-${oldest.id}") {
                        ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
                    } else {
                        ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797400000.000000"))
                    }
                }

                f.processor.process(reply("r1", "1797426563.881159"))

                f.messages.statusAsked.size shouldBe 5
                f.messages.statusAsked.contains("agentos-case-${oldest.id}") shouldBe false
                f.created.size shouldBe 7
                f.created.last().externalThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
                f.counted("agentos.chatbridge.thread.resolution", "kind", "new") shouldBe 1
            }
        }

        "FLAG ON, a candidate whose status is unknown, FAILED, another thread id, not SENT, or an exception is skipped: no match makes a new case keyed by the thread" {
            runTest {
                listOf<(String) -> ProactiveResult>(
                    { ProactiveResult.Unknown },
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.FAILED, "1797426563.881159")) },
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.QUEUED, "1797426563.881159")) },
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.UNKNOWN, "1797426563.881159")) },
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881160")) },
                    { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, null)) },
                    { ProactiveResult.Rejected("status=500") },
                    { throw IllegalStateException("boom") },
                ).forEach { status ->
                    val f = slackOn()
                    f.processor.process(top("e1", ts1))
                    f.messages.statusAsked.clear()
                    f.messages.statusOf = status

                    f.processor.process(reply("r1", "1797426563.881159"))

                    f.created.size shouldBe 2
                    f.created.last().externalThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
                    f.database.cases.getValue(f.created.first().id).externalReplyThreadId shouldBe null
                    f.client.posted.last().answers.size shouldBe 1
                }
            }
        }

        "FLAG ON, a thread reply with no case behind it makes a new case keyed by the thread, answered by callback, and nothing is guessed from time or order" {
            runTest {
                val f = slackOn()

                f.processor.process(reply("r1", "1797426563.881159"))

                f.created.single().externalThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
                f.messages.sends shouldBe emptyList()
                f.messages.statusAsked shouldBe emptyList()
                f.counted("agentos.chatbridge.thread.resolution", "kind", "new") shouldBe 1
            }
        }

        "FLAG ON, a lazy search whose candidates cannot be read fails open: a new case keyed by the thread, no exception, nothing posted as a failure" {
            runTest {
                val f = slackOn()
                every { f.caseService.findReplyCandidates(any(), any(), any(), any()) } throws IllegalStateException("neo4j down")

                f.processor.process(reply("r1", "1797426563.881159"))

                f.created.single().externalThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
                f.messages.statusAsked shouldBe emptyList()
                f.client.posted.last().answers.size shouldBe 1
            }
        }

        "FLAG ON, a case that already knows its bot message is not asked about again by the lazy step" {
            runTest {
                val f = slackOn()
                f.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159")) }
                f.processor.process(top("e1", ts1))
                f.messages.statusAsked.clear()

                f.processor.process(reply("r1", "1797400000.000000"))

                f.messages.statusAsked shouldBe emptyList()
                f.created.size shouldBe 2
            }
        }

        "FLAG ON, the proactive POST: a 202 closes the event with an empty callback, once" {
            runTest {
                val f = slackOn()

                f.processor.process(top("e1", ts1))

                f.messages.sends.size shouldBe 1
                f.client.posted.size shouldBe 1
                f.client.posted.single().answers shouldBe emptyList()
                f.counted("agentos.chatbridge.proactive", "result", "sent") shouldBe 1
            }
        }

        "FLAG ON, a 409 means the message already exists: the event is closed with an empty callback and nothing else is posted" {
            runTest {
                val f = slackOn()
                f.messages.sendResults = listOf(ProactiveResult.Conflict)

                f.processor.process(top("e1", ts1))

                f.messages.sends.size shouldBe 1
                f.client.posted.single().answers shouldBe emptyList()
                f.counted("agentos.chatbridge.proactive", "result", "conflict") shouldBe 1
            }
        }

        "FLAG ON, a 5xx or a timeout twice: the callback carries the full answer, and the fallback is counted" {
            runTest {
                listOf(ProactiveResult.Rejected("status=503"), ProactiveResult.Rejected("HttpTimeoutException")).forEach { failure ->
                    val f = slackOn()
                    f.messages.sendResults = listOf(failure)

                    f.processor.process(top("e1", ts1))

                    f.messages.sends.size shouldBe 2
                    f.messages.sends.map { it.messageId }.toSet().size shouldBe 1
                    f.client.posted.single().answers.single().markdown shouldBe "[Astra] You have 3 missions."
                    f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
                    f.counted("agentos.chatbridge.proactive", "result", "callback_fallback") shouldBe 1
                    f.counted("agentos.chatbridge.proactive", "result", "retry_failed") shouldBe 1
                    f.messages.statusAsked shouldBe emptyList()
                }
            }
        }

        "FLAG ON, an exception thrown by the client is a failure like a status: retried once, then the callback" {
            runTest {
                val f = slackOn()
                f.messages.sendThrows = IllegalStateException("client broke")

                f.processor.process(top("e1", ts1))

                f.messages.sends.size shouldBe 2
                f.client.posted.single().answers.single().markdown shouldBe "[Astra] You have 3 missions."
            }
        }

        "FLAG ON, a first failure followed by a 202 on the retry is delivered proactively only: no callback with an answer" {
            runTest {
                val f = slackOn()
                f.messages.sendResults = listOf(ProactiveResult.Rejected("status=503"), ProactiveResult.Accepted())

                f.processor.process(top("e1", ts1))

                f.messages.sends.size shouldBe 2
                f.client.posted.single().answers shouldBe emptyList()
                f.counted("agentos.chatbridge.proactive", "result", "sent") shouldBe 1
                f.counted("agentos.chatbridge.proactive", "result", "callback_fallback") shouldBe 0
            }
        }

        "FLAG ON, a first failure followed by a 409 on the retry is delivered too" {
            runTest {
                val f = slackOn()
                f.messages.sendResults = listOf(ProactiveResult.Rejected("status=503"), ProactiveResult.Conflict)

                f.processor.process(top("e1", ts1))

                f.client.posted.single().answers shouldBe emptyList()
            }
        }

        "FLAG ON, a message with no email goes by the callback: there is nobody to address" {
            runTest {
                val f = slackOn()

                f.processor.process(event(eventId = "e1", channel = "SLACK", messageId = "D1/$ts1", email = "jane@acme.com").copy(identity = ChatBridgeEvent.Identity(email = "  ")))

                f.messages.sends shouldBe emptyList()
            }
        }

        "FLAG ON, a failure of the proactive delivery loses the thread link and nothing else: the case, its reply and its answer id are the same" {
            runTest {
                val f = slackOn()
                f.messages.sendResults = listOf(ProactiveResult.Rejected("status=500"))

                f.processor.process(top("e1", ts1))

                f.created.single().externalThreadId shouldBe "chat-bridge:SLACK:$ts1"
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
                f.database.cases.getValue(f.created.single().id).externalReplyThreadId shouldBe null
            }
        }

        "FLAG ON, whatever is posted for a top-level event that belongs to a case goes through the proactive API: the text AgentOS writes too" {
            runTest {
                val cases =
                    listOf<Pair<(Fixture) -> Unit, String>>(
                        { f: Fixture -> f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.RUNNING)) } to texts.stillRunning,
                        { f: Fixture -> f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.ERROR)) } to texts.error,
                    )
                cases.forEach { (arrange, expected) ->
                    val f = slackOn()
                    arrange(f)

                    f.processor.process(top("e1", ts1))

                    f.messages.sends.single().markdown shouldBe expected
                    f.client.posted.single().answers shouldBe emptyList()
                }
            }
        }

        "FLAG ON, a top-level message whose case cannot take it, a new case dropped, answers by callback: there is no case to link a thread to" {
            runTest {
                val f = slackOn()
                f.sendOverride = { ChatBridgeSendResult.Refused("workspace removed") }

                f.processor.process(top("e1", ts1))

                f.deleted shouldContainExactly listOf(f.created.single().id)
                f.messages.sends shouldBe emptyList()
                f.client.posted.single().answers.single().answerId shouldBe null
            }
        }

        // ---- the lazy search is bounded: a degraded bridge makes a reply start a new case, it never blocks ----

        "FLAG ON, the lazy search stops asking when its time budget is spent: the remaining candidates are skipped, a new case is made, and it is counted" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(conversationPerMessageChannels = listOf("SLACK")), lazyBudgetMs = 150)
                (1..5).forEach { f.processor.process(top("e$it", "17974212${it}0.60060$it")) }
                f.messages.statusAsked.clear()
                val target = f.created.first()
                f.messages.statusOf = { id ->
                    Thread.sleep(100)
                    if (id == "agentos-case-${target.id}") {
                        ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
                    } else {
                        ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797400000.000000"))
                    }
                }

                f.processor.process(reply("r1", "1797426563.881159"))

                // 100 ms a call and 150 ms of budget: two calls fit, the matching case is the fifth in line and is never asked.
                (f.messages.statusAsked.size < 5) shouldBe true
                f.messages.statusAsked.contains("agentos-case-${target.id}") shouldBe false
                f.created.size shouldBe 6
                f.created.last().externalThreadId shouldBe "chat-bridge:SLACK:1797426563.881159"
                f.counted("agentos.chatbridge.thread.lazy", "result", "budget_exhausted") shouldBe 1
                f.counted("agentos.chatbridge.thread.lazy", "result", "matched") shouldBe 0
            }
        }

        "FLAG ON, a slow bridge that still answers within the budget is matched, and counted matched" {
            runTest {
                val f = slackOn()
                f.processor.process(top("e1", ts1))
                f.messages.statusAsked.clear()
                f.messages.statusOf = {
                    Thread.sleep(50)
                    ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797426563.881159"))
                }

                f.processor.process(reply("r1", "1797426563.881159"))

                f.created.size shouldBe 1
                f.counted("agentos.chatbridge.thread.lazy", "result", "matched") shouldBe 1
                f.counted("agentos.chatbridge.thread.resolution", "kind", "lazy") shouldBe 1
            }
        }

        "FLAG ON, a lazy search with no match inside the budget is counted none, and one with no candidates too" {
            runTest {
                val f = slackOn()
                f.processor.process(top("e1", ts1))
                f.messages.statusOf = { ProactiveResult.Accepted(ProactiveStatus(ProactiveState.SENT, "1797400000.000000")) }

                f.processor.process(reply("r1", "1797426563.881159"))

                f.counted("agentos.chatbridge.thread.lazy", "result", "none") shouldBe 1
                f.counted("agentos.chatbridge.thread.lazy", "result", "budget_exhausted") shouldBe 0

                val empty = slackOn()
                empty.processor.process(reply("r2", "1797426563.881159"))
                empty.counted("agentos.chatbridge.thread.lazy", "result", "none") shouldBe 1
            }
        }

        "the budget of the lazy search is 4 seconds and a lazy call is at most 2 seconds: five candidates cannot hold the lock for 50 seconds" {
            ChatBridgeEventProcessor.LAZY_BUDGET_MS shouldBe 4_000L
            (HttpChatBridgeMessageClient.STATUS_CONNECT_TIMEOUT_MS + HttpChatBridgeMessageClient.STATUS_REQUEST_TIMEOUT_MS <= 2_000L) shouldBe true
        }


        "FLAG ON, the proactive message is addressed to the email TRIMMED but not lower-cased: a padded email does not make the POST fail" {
            runTest {
                val f = slackOn()

                f.processor.process(top("e1", ts1, email = "  Jane@Acme.com \n"))

                f.messages.sends.single().email shouldBe "Jane@Acme.com"
                f.client.posted.single().answers shouldBe emptyList()
            }
        }


        "FLAG ON, an event whose closing callback was refused is closed once more, the same event id and sequence, and the final failure is counted" {
            runTest {
                val retried = slackOn()
                retried.client.refusals = 1

                retried.processor.process(top("e1", ts1))

                retried.client.posted.map { it.eventId to it.sequence } shouldContainExactly listOf("e1" to 0, "e1" to 0)
                retried.client.posted.all { it.answers.isEmpty() } shouldBe true
                retried.counted("agentos.chatbridge.proactive", "result", "close_failed") shouldBe 0

                val lost = slackOn()
                lost.client.refusals = 5

                lost.processor.process(top("e1", ts1))

                lost.client.posted.size shouldBe 2
                lost.counted("agentos.chatbridge.proactive", "result", "close_failed") shouldBe 1
            }
        }

        "FLAG ON, a closing callback that throws is retried once and never fails the event" {
            runTest {
                val f = slackOn()
                f.client.failure = IllegalStateException("bridge down")

                f.processor.process(top("e1", ts1))

                f.client.posted.size shouldBe 2
                f.counted("agentos.chatbridge.proactive", "result", "close_failed") shouldBe 1
            }
        }

        "FLAG ON, a closing callback taken at the first attempt is not repeated" {
            runTest {
                val f = slackOn()

                f.processor.process(top("e1", ts1))

                f.client.posted.size shouldBe 1
                f.counted("agentos.chatbridge.proactive", "result", "close_failed") shouldBe 0
            }
        }


        "FLAG ON, the same top-level event again after a restart: the same case, no second user message, and the SAME proactive message id" {
            runTest {
                val before = slackOn()
                before.processor.process(top("once", ts1))
                val caseId = before.created.single().id
                val after = Fixture(properties = before.properties, database = before.database)

                after.processor.process(top("once", ts1))

                after.created shouldBe emptyList()
                after.sent shouldBe emptyList()
                after.messages.sends.map { it.messageId } shouldContainExactly listOf("agentos-case-$caseId")
                before.messages.sends.map { it.messageId } shouldContainExactly listOf("agentos-case-$caseId")
                before.database.log.getValue(caseId).count { it is MessageEvent && it.actor.role == ActorRole.USER } shouldBe 1
                after.client.posted.single().answers shouldBe emptyList()
            }
        }

        "FLAG ON, a replay whose reply text changed meanwhile gets a 409 and posts nothing more: the message already exists" {
            runTest {
                val before = slackOn()
                before.processor.process(top("once", ts1))
                val after = Fixture(properties = before.properties, database = before.database)
                after.messages.sendResults = listOf(ProactiveResult.Conflict)

                after.processor.process(top("once", ts1))

                after.client.posted.single().answers shouldBe emptyList()
                after.counted("agentos.chatbridge.proactive", "result", "conflict") shouldBe 1
            }
        }

        // =====================================================================================================
        // Replays
        // =====================================================================================================

        "a replay after a restart, with an empty cache, creates no case and stores no message, and posts the reply already logged" {
            runTest {
                val before = Fixture()
                before.reply = { "The logged reply." }
                before.processor.process(event(eventId = "once"))
                val after = Fixture(database = before.database)

                after.processor.process(event(eventId = "once"))

                after.created shouldBe emptyList()
                after.sent shouldBe emptyList()
                after.reopened shouldBe emptyList()
                before.database.log.getValue(before.created.single().id).count { it is MessageEvent && it.actor.role == ActorRole.USER } shouldBe 1
                after.markdown() shouldBe "[Astra] The logged reply."
                after.client.posted.single().answers.single().answerId shouldBe before.created.single().id.toString()
            }
        }

        "a replay whose turn died with the process posts the stuck text at once, without waiting for the watch" {
            runTest {
                val before = Fixture()
                before.after = { _, _ -> emptyList() }
                before.persistedStatus = CaseStatus.RUNNING
                before.processor.process(event(eventId = "died"))
                val after = Fixture(database = before.database)
                after.persistedStatus = CaseStatus.RUNNING

                val started = testScheduler.currentTime
                after.processor.process(event(eventId = "died"))

                after.sent shouldBe emptyList()
                after.created shouldBe emptyList()
                after.markdown() shouldBe texts.stuck
                testScheduler.currentTime shouldBe started
            }
        }

        "a replay whose case claims to run while nothing runs it is dead too, even with a live runtime" {
            runTest {
                val before = Fixture()
                before.after = { _, _ -> emptyList() }
                before.processor.process(event(eventId = "died"))
                val after = Fixture(database = before.database)
                after.runtime = after.runtimeWith(MutableStateFlow(CaseStatus.RUNNING), rehydratedInFlight = true)
                every { after.caseService.hasRunningExecutions(any()) } returns false

                val started = testScheduler.currentTime
                after.processor.process(event(eventId = "died"))

                after.markdown() shouldBe texts.stuck
                testScheduler.currentTime shouldBe started
            }
        }

        "a replay whose turn is still running is waited for as usual, and the reply is posted when it comes" {
            runTest {
                val before = Fixture()
                before.after = { _, _ -> emptyList() }
                before.processor.process(event(eventId = "slow"))
                val caseId = before.created.single().id
                val after = Fixture(database = before.database)
                val status = MutableStateFlow(CaseStatus.RUNNING)
                after.runtime = after.runtimeWith(status)
                every { after.caseService.hasRunningExecutions(any()) } returns true
                launch {
                    delay(1_000)
                    before.database.log.getValue(caseId) += agentTurn(caseId, "Done at last.")
                    status.value = CaseStatus.IDLE
                }

                after.processor.process(event(eventId = "slow"))

                after.markdown() shouldBe "[Astra] Done at last."
                after.sent shouldBe emptyList()
            }
        }

        "the replay check is global: the reply comes from the case that holds the event, even when the conversation moved on to another" {
            runTest {
                val f = Fixture()
                f.reply = { "reply of the first case" }
                f.processor.process(event(eventId = "moved"))
                val first = f.created.single()
                // A newer case of the same conversation appears (e.g. created by another instance between two attempts).
                val newer = Case(metadata = EntityMetadata(createdBy = jane.id.toString()), namespaceId = namespaceId, externalThreadId = "chat-bridge:SLACK")
                f.database.cases[newer.id] = newer
                f.database.order += newer.id
                f.database.grants += jane.id.toString() to newer.id
                val restarted = Fixture(database = f.database)

                restarted.processor.process(event(eventId = "moved"))

                restarted.sent shouldBe emptyList()
                restarted.created shouldBe emptyList()
                restarted.markdown() shouldBe "[Astra] reply of the first case"
                restarted.client.posted.single().answers.single().answerId shouldBe first.id.toString()
            }
        }

        "a replay the service itself recognises after the check, a race, is answered from the case that holds it, and the new case is dropped" {
            runTest {
                val f = Fixture()
                f.processor.process(event(eventId = "e1"))
                val firstCase = f.created.single()
                val storedEvent = f.database.log.getValue(firstCase.id).filterIsInstance<MessageEvent>().first { it.actor.role == ActorRole.USER }
                f.setStatus(firstCase.id, CaseStatus.IDLE)
                f.database.grants.clear()
                f.sendOverride = { ChatBridgeSendResult.Duplicate(firstCase.id, storedEvent.id) }

                f.processor.process(event(eventId = "e2"))

                f.created.size shouldBe 2
                f.deleted shouldContainExactly listOf(f.created.last().id)
                f.markdown(1) shouldBe "[Astra] You have 3 missions."
            }
        }

        // =====================================================================================================
        // What is posted for the turn
        // =====================================================================================================

        "a web message posted while the turn runs, before its reply, does not change what the chat receives" {
            runTest {
                val f = Fixture()
                f.after = { caseId, _ -> listOf(webMessage(caseId, "typed on the web")) + agentTurn(caseId, "the reply to the web message") }

                f.processor.process(event())

                f.markdown() shouldBe texts.error
            }
        }

        "a web message posted after the reply of the turn does not change it either" {
            runTest {
                val f = Fixture()
                f.after = { caseId, _ -> agentTurn(caseId, "the real reply") + webMessage(caseId, "typed on the web") + agentTurn(caseId, "reply to the web") }

                f.processor.process(event())

                f.markdown() shouldBe "[Astra] the real reply"
            }
        }

        "a turn that ended without any agent message is a failure at once, without waiting for the watch" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.IDLE))
                f.after = { caseId, _ -> listOf(AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Astra")) }
                val started = testScheduler.currentTime

                f.processor.process(event())

                f.markdown() shouldBe texts.error
                testScheduler.currentTime shouldBe started
            }
        }

        "the reply is read from the live runtime when there is one, not from the database" {
            runTest {
                val f = Fixture()
                f.runtime = f.runtimeWith(MutableStateFlow(CaseStatus.IDLE))

                f.processor.process(event())

                f.markdown() shouldBe "[Astra] You have 3 missions."
                verify(exactly = 0) { f.caseEventService.findByParent(any()) }
            }
        }

        "an unanswered question of the turn is posted with the invitation to continue on the web, and the link of the case when configured" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = linkTemplate))
                f.after = { caseId, _ ->
                    listOf(
                        QuestionEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Astra", question = "Which room?"),
                        AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Astra"),
                    )
                }

                f.processor.process(event())

                f.markdown() shouldBe
                    "[Astra] Which room?\n\nAstra needs your answer to continue. You'll find this conversation in Astra on Whoz.\n" +
                    "https://astra.example.com/agentos/home?ns=$namespaceId&case=${f.created.single().id}"
            }
        }
    })
