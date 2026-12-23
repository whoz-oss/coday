package io.whozoss.agentos.chatbridge

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.datatest.withData
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.clearMocks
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
import kotlinx.coroutines.yield
import org.springframework.cache.caffeine.CaffeineCache
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for [ChatBridgeEventProcessor], through `process` (the work of one event) and `accept` (the claim of its
 * id). No Spring context, no network. `Fixture` is the default world: one user who reads the namespace of tenant
 * `acme-42` and has a usable default agent there, cases that end IDLE with an answer, and a client that records. The
 * user service knows `findActiveByEmail` only, so any other way to resolve or create a user fails the event.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatBridgeEventProcessorUnitSpec :
    StringSpec({
        val texts = ChatBridgeTexts(product = "Whoz", assistant = "Astra")
        val namespaceId: UUID = UUID.randomUUID()
        val namespace = Namespace(metadata = EntityMetadata(id = namespaceId), name = "Acme", externalId = "acme-42")
        val otherNamespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Beta", externalId = "beta-7")
        val jane = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "jane-ext", email = "jane@acme.com", firstname = "Jane", lastname = "Doe")

        /** What a turn records when it ends with [answer] as the final message of the agent. */
        fun turn(
            caseId: UUID,
            answer: String,
        ): List<CaseEvent> {
            val user = Actor(id = jane.id.toString(), displayName = "Jane", role = ActorRole.USER)
            val agent = Actor(id = UUID.randomUUID().toString(), displayName = "Astra", role = ActorRole.AGENT)
            return listOf(
                MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = user, content = listOf(MessageContent.Text("@Astra hi"))),
                MessageEvent(namespaceId = namespaceId, caseId = caseId, actor = agent, content = listOf(MessageContent.Text(answer))),
                AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "Astra"),
            )
        }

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
        class RecordingClient : ChatBridgeAnswerClient {
            val posted = CopyOnWriteArrayList<AnswerCallback>()
            var failure: Throwable? = null

            override fun post(callback: AnswerCallback) {
                posted += callback
                failure?.let { throw it }
            }

            fun markdownOf(index: Int = 0): String = posted[index].answers.single().markdown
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
        ) {
            val created = CopyOnWriteArrayList<Case>()
            val deleted = CopyOnWriteArrayList<UUID>()
            val client = RecordingClient()

            /** What the user service finds for an email: by default, jane. */
            var usersFound: List<User> = listOf(jane)
            var canReadNamespace = true

            /** The namespaces the user reads, null for all of them (when [canReadNamespace]). */
            var readable: Set<UUID>? = null
            var namespacesByExternalId: Map<String, Namespace> = mapOf("acme-42" to namespace, "beta-7" to otherNamespace)
            var defaultAgent: String? = "Astra"
            var grantFailure: Throwable? = null
            var sendFailure: Throwable? = null

            /** The live runtime of a case, null when it already ended and was evicted. */
            var runtime: CaseRuntime? = null
            var persistedStatus: CaseStatus? = CaseStatus.IDLE
            var costPaused = false
            var canWriteCase = true

            /** What the service finds for a case id, when not the default case made from [persistedStatus]. */
            var caseOf: ((UUID) -> Case?)? = null
            var events: (UUID) -> List<CaseEvent> = { id -> turn(id, "You have 3 missions.") }

            val userService =
                mockk<UserService> {
                    every { findActiveByEmail(any()) } answers { usersFound }
                }
            val permissionService =
                mockk<PermissionService> {
                    every { hasPermission(jane.id.toString(), EntityType.NAMESPACE, any(), Action.READ) } answers {
                        canReadNamespace && readable?.contains(UUID.fromString(thirdArg())) != false
                    }
                    every { hasPermission(any(), EntityType.CASE, any(), Action.WRITE) } answers { canWriteCase }
                    every { grantPermission(any(), any(), any(), any()) } answers { grantFailure?.let { throw it } ?: Unit }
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
                        firstArg<Case>().also { created += it }
                    }
                    every { delete(any()) } answers {
                        deleted += firstArg<UUID>()
                        true
                    }
                    every { addMessage(any(), any(), any(), any(), any()) } answers {
                        sendFailure?.let { throw it } ?: Unit
                    }
                    every { findActiveRuntime(any()) } answers { runtime }
                    every { getCaseRuntime(any()) } answers { runtime ?: error("no runtime") }
                    every { findById(any(), any()) } answers {
                        (caseOf?.let { it(firstArg()) })
                            ?: persistedStatus?.takeIf { caseOf == null }?.let { Case(metadata = EntityMetadata(id = firstArg()), namespaceId = namespaceId, status = it) }
                    }
                }
            val caseEventService =
                mockk<CaseEventService>(relaxed = true) {
                    every { findByParent(any()) } answers { events(firstArg()) }
                }
            val nodes = ConcurrentHashMap<String, ChatBridgeConversation>()
            val conversations =
                mockk<ChatBridgeConversationRepository> {
                    every { findById(any<String>()) } answers { Optional.ofNullable(nodes[firstArg()]) }
                    every { save(any<ChatBridgeConversation>()) } answers { firstArg<ChatBridgeConversation>().also { nodes[it.id] = it } }
                }
            val processor =
                ChatBridgeEventProcessor(
                    userService = userService,
                    permissionService = permissionService,
                    namespaceService = namespaceService,
                    agentService = agentService,
                    agentConfigProperties = AgentConfigProperties(agentName = "Astra"),
                    userSessionContextResolver = UserSessionContextResolver(provider),
                    turns =
                        ChatBridgeTurnService(
                            caseService = caseService,
                            caseEventService = caseEventService,
                            conversations = conversations,
                            runCostService = runCostService,
                            permissionService = permissionService,
                            properties = properties,
                        ),
                    answerClient = client,
                    properties = properties,
                    cacheManager = ChatBridgeCacheConfiguration.cacheManagerOf(properties, clock),
                    scope = CoroutineScope(UnconfinedTestDispatcher()),
                )

            fun markdown(index: Int = 0): String = client.markdownOf(index)
        }

        fun event(
            eventId: String = "event-1",
            email: String? = "jane@acme.com",
            text: String = "What are my missions?",
            tenantId: String? = "acme-42",
            conversation: ChatBridgeEvent.Conversation? = null,
        ) = ChatBridgeEvent(
            eventId = eventId,
            type = ChatBridgeEvent.EventType.MESSAGE,
            identity = ChatBridgeEvent.Identity(email = email),
            input = ChatBridgeEvent.Input(type = ChatBridgeEvent.InputType.TEXT, text = text),
            tenant = tenantId?.let { ChatBridgeEvent.Tenant(id = it) },
            conversation = conversation,
        )

        "a message of a known user creates a case in the namespace of the tenant, with the raw text, as that user" {
            runTest {
                val f = Fixture()
                val contentSlot = slot<List<MessageContent>>()
                val actorSlot = slot<Actor>()

                f.processor.process(event(text = "What are my missions?"))

                f.created.single().namespaceId shouldBe namespaceId
                verify(exactly = 1) { f.caseService.create(any()) }
                verify(exactly = 1) {
                    f.caseService.addMessage(
                        caseId = f.created.single().id,
                        actor = capture(actorSlot),
                        content = capture(contentSlot),
                    )
                }
                actorSlot.captured shouldBe Actor(id = jane.id.toString(), displayName = "Jane Doe", role = ActorRole.USER)
                contentSlot.captured shouldBe listOf(MessageContent.Text("What are my missions?"))
            }
        }

        "the user is given ADMIN on the case, so that it is listed in their conversations" {
            runTest {
                val f = Fixture()

                f.processor.process(event())

                verify(exactly = 1) {
                    f.permissionService.grantPermission(jane.id.toString(), EntityType.CASE, f.created.single().id.toString(), PermissionRelation.ADMIN)
                }
            }
        }

        "the case is titled by the first words of the message, on one line, at most 80 characters" {
            runTest {
                val f = Fixture()

                f.processor.process(event(eventId = "e1", text = "  What\nare   my\tmissions? "))
                f.processor.process(event(eventId = "e2", text = "x".repeat(200)))

                f.created.map { it.title } shouldContainExactly listOf("What are my missions?", "x".repeat(80))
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
                val contextSlot = slot<Map<String, Any?>>()

                f.processor.process(event())

                verify(exactly = 1) {
                    f.caseService.addMessage(caseId = any(), actor = any(), content = any(), sessionContext = capture(contextSlot))
                }
                contextSlot.captured shouldBe mapOf(SessionContextKeys.PREFERRED_LANGUAGE to "fr")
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
                val contextSlot = slot<Map<String, Any?>>()

                f.processor.process(event())

                asked shouldContainExactly listOf(jane.externalId to namespaceId)
                verify(exactly = 1) {
                    f.caseService.addMessage(caseId = any(), actor = any(), content = any(), sessionContext = capture(contextSlot))
                }
                contextSlot.captured shouldBe mapOf("userContext" to mapOf("talentId" to "t1"))
            }
        }

        "the text is sent as written: a leading mention is passed on unchanged, and no agent is prefixed" {
            runTest {
                val f = Fixture()
                val contentSlot = slot<List<MessageContent>>()

                f.processor.process(event(text = "@Other what is my day?"))

                verify(exactly = 1) { f.caseService.addMessage(caseId = any(), actor = any(), content = capture(contentSlot)) }
                contentSlot.captured shouldBe listOf(MessageContent.Text("@Other what is my day?"))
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

        "two events create two distinct cases and get two answers" {
            runTest {
                val f = Fixture()
                var next = 0
                every { f.caseService.create(any()) } answers {
                    firstArg<Case>().copy(metadata = EntityMetadata(id = UUID.nameUUIDFromBytes("case-${next++}".toByteArray()))).also { f.created += it }
                }

                f.processor.process(event(eventId = "e1"))
                f.processor.process(event(eventId = "e2"))

                f.created.size shouldBe 2
                f.created.map { it.id }.toSet().size shouldBe 2
                f.client.posted.map { it.eventId } shouldContainExactly listOf("e1", "e2")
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

        withData(
            nameFn = { "a tenant id of ${it?.length ?: "no"} characters that is absent, blank or malformed (${it?.take(12)?.replace("\n", "\\n")}) is a misconfigured bridge: one message, no case, no lookup at all" },
            listOf(null, "", " ", " acme-42", "acme-42 ", "acme 42", "user:abc", "acme/42", "acme\n42", "é", "x".repeat(65)),
        ) { tenant ->
            runTest {
                val f = Fixture()
                f.usersFound = emptyList()

                f.processor.process(event(tenantId = tenant))

                f.created shouldContainExactly emptyList()
                f.client.posted.single().answers.single().markdown shouldBe texts.bridgeMisconfigured
                f.client.posted.single().answers.single().answerId shouldBe null
                verify(exactly = 0) { f.namespaceService.findByExternalId(any()) }
                verify(exactly = 0) { f.userService.findActiveByEmail(any()) }
            }
        }

        withData(
            nameFn = { "the tenant id '${it.take(12)}' (${it.length} characters of letters, digits, dot, underscore, dash) is looked up exactly as received" },
            "a", "A-b_c.9", "x".repeat(64),
        ) { tenant ->
            runTest {
                val f = Fixture()

                f.processor.process(event(tenantId = tenant))

                verify(exactly = 1) { f.namespaceService.findByExternalId(tenant) }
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

            f.created.size shouldBe 5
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

            f.created.size shouldBe 2
            f.deleted shouldContainExactly emptyList()
            f.client.posted.map { it.eventId } shouldContainExactly listOf("e1", "e2")
        }

        withData(
            nameFn = { "a ${it::class.simpleName} of the context creates no case, the user is told, and the upstream body is not" },
            UserContextResult.PermanentFailure("404 secret upstream body"),
            UserContextResult.TransientFailure("503 secret upstream body"),
        ) { failure ->
            runTest {
                val provider = mockk<UserContextProvider> { every { provideUserContext(any(), any()) } returns failure }
                val f = Fixture(provider = provider)

                f.processor.process(event())

                f.created shouldContainExactly emptyList()
                f.markdown() shouldBe texts.error
                f.markdown() shouldNotContain "secret"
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
                verify(exactly = 0) { f.caseService.addMessage(any(), any(), any(), any(), any()) }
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
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.ERROR) }

                f.processor.process(event())

                f.markdown() shouldBe texts.error
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
            }
        }

        "a case that was killed is a failure text" {
            runTest {
                val f = Fixture()
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.KILLED) }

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
                f.runtime = mockk { every { statusFlow } returns status }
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
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.RUNNING) }

                f.processor.process(event())

                f.markdown() shouldBe texts.stillRunning
                f.created.size shouldBe 1
            }
        }

        "a run held at its cost threshold is told within the watch, with its own sentence and not the error" {
            runTest {
                val f = Fixture()
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.RUNNING) }
                f.costPaused = true

                f.processor.process(event())

                f.markdown() shouldBe texts.costLimit
                f.markdown() shouldNotBe texts.error
                verify(exactly = 1) { f.runCostService.isPaused(f.created.single().id) }
            }
        }

        "an unanswered question is posted with the invitation to continue on the web, and the link of the case when configured" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = "https://astra.example.com/agentos/home?ns={namespaceId}&case={caseId}"))
                f.events = { id ->
                    val agent = Actor(id = UUID.randomUUID().toString(), displayName = "Astra", role = ActorRole.AGENT)
                    val user = Actor(id = jane.id.toString(), displayName = "Jane", role = ActorRole.USER)
                    listOf(
                        MessageEvent(namespaceId = namespaceId, caseId = id, actor = user, content = listOf(MessageContent.Text("@Astra book a room"))),
                        io.whozoss.agentos.sdk.caseEvent.QuestionEvent(
                            namespaceId = namespaceId,
                            caseId = id,
                            agentId = UUID.randomUUID(),
                            agentName = "Astra",
                            question = "Which room?",
                        ),
                        AgentFinishedEvent(namespaceId = namespaceId, caseId = id, agentId = UUID.randomUUID(), agentName = agent.displayName),
                    )
                }

                f.processor.process(event())

                val caseId = f.created.single().id
                f.markdown() shouldBe
                    "[Astra] Which room?\n\nAstra needs your answer to continue. You'll find this conversation in Astra on Whoz.\n" +
                    "https://astra.example.com/agentos/home?ns=$namespaceId&case=$caseId"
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
                val contentSlot = slot<List<MessageContent>>()

                f.processor.process(appObjectMapper.readValue(hostile, ChatBridgeEvent::class.java))

                f.created.single().namespaceId shouldBe namespaceId
                verify(exactly = 1) { f.caseService.addMessage(caseId = f.created.single().id, actor = any(), content = capture(contentSlot)) }
                contentSlot.captured shouldBe listOf(MessageContent.Text("What are my missions?"))
                verify(exactly = 0) { f.namespaceService.findByExternalId(not("acme-42")) }
                verify(exactly = 0) { f.agentService.resolveAgentName(any(), not(namespaceId), any()) }
                f.client.posted.single().eventId shouldBe "hostile-1"
                f.markdown() shouldBe "[Astra] You have 3 missions."
            }
        }

        "a runtime already IDLE with its answer when the watch starts posts that answer, once" {
            runTest {
                val f = Fixture()
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.IDLE) }

                f.processor.process(event())

                f.client.posted.size shouldBe 1
                f.markdown() shouldBe "[Astra] You have 3 missions."
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
            }
        }

        withData(
            nameFn = { "a runtime still $it when the watch starts is waited for: nothing is posted before it is IDLE, and the answer is read after" },
            CaseStatus.CREATED, CaseStatus.PENDING,
        ) { initial ->
            runTest {
                val f = Fixture()
                val status = MutableStateFlow(initial)
                f.runtime = mockk { every { statusFlow } returns status }
                // Before the turn hands back the log holds the user message only, so an early read finds no answer.
                f.events = { id ->
                    when (status.value) {
                        CaseStatus.IDLE -> turn(id, "You have 3 missions.")
                        else -> turn(id, "unused").take(1)
                    }
                }
                launch {
                    delay(1_500)
                    status.value = CaseStatus.RUNNING
                    delay(1_000)
                    f.client.posted.size shouldBe 0
                    status.value = CaseStatus.IDLE
                }

                f.processor.process(event())

                f.client.posted.size shouldBe 1
                f.markdown() shouldBe "[Astra] You have 3 missions."
            }
        }

        "a watch that ends by timeout posts the still-running sentence and the link of the case on its own line, never silence" {
            runTest {
                val f = Fixture(properties = Fixture().properties.copy(caseLinkTemplate = "https://astra.example.com/agentos/home?ns={namespaceId}&case={caseId}"))
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.RUNNING) }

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
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.ERROR) }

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
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.RUNNING) }

                f.processor.process(event())

                f.markdown() shouldContain "\nhttps://app.example.com/acme-42/cases/${f.created.single().id}"
                f.markdown() shouldNotContain "{"
                f.markdown() shouldNotContain namespaceId.toString()
            }
        }

        "without a link template no link is ever added" {
            runTest {
                val f = Fixture()
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.RUNNING) }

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

        // ---- Conversations -------------------------------------------------------------------------------------------

        val thread1 = ChatBridgeEvent.Conversation(channel = "slack", conversationId = "C1", newThreadId = "t1")
        val replyIn1 = ChatBridgeEvent.Conversation(channel = "slack", conversationId = "C1", threadId = "t1")

        /** A runtime whose claim is a flag, as the real one: [claims] and [releases] count the in-memory calls. */
        class FakeRuntime(
            val caseId: UUID,
            val status: MutableStateFlow<CaseStatus> = MutableStateFlow(CaseStatus.IDLE),
        ) {
            val claimed = AtomicBoolean(false)
            val published = CopyOnWriteArrayList<CaseStatus>()
            var publishFailure: Throwable? = null
            val runtime: CaseRuntime =
                mockk {
                    every { id } returns caseId
                    every { this@mockk.namespaceId } returns namespaceId
                    every { statusFlow } returns status
                    every { claimPending() } answers { if (claimed.compareAndSet(false, true)) CaseStatus.PENDING else null }
                    every { claimCancelPending() } answers { if (claimed.compareAndSet(true, false)) CaseStatus.IDLE else null }
                    every { publishStatus(any()) } answers {
                        published += firstArg<CaseStatus>()
                        publishFailure?.let { throw it }
                    }
                }
        }

        /** A fixture that has already started the case of [thread1]; the next event of [replyIn1] continues it. */
        fun startedConversation(): Triple<Fixture, UUID, FakeRuntime> {
            val f = Fixture()
            runBlocking { f.processor.process(event(eventId = "first", conversation = thread1)) }
            val caseId = f.created.single().id
            val fake = FakeRuntime(caseId)
            f.runtime = fake.runtime
            every { f.caseService.getCaseRuntime(caseId) } returns fake.runtime
            f.client.posted.clear()
            return Triple(f, caseId, fake)
        }

        fun added(
            f: Fixture,
            caseId: UUID,
            times: Int,
        ) = verify(exactly = times) { f.caseService.addMessage(caseId, any(), any(), any(), any()) }

        "a message with a conversation starts a case and remembers it; the reply of its thread continues that case, with its own reply" {
            val (f, caseId, fake) = startedConversation()
            f.nodes.values.single().caseId shouldBe caseId.toString()
            val saved = f.nodes.values.single()

            runBlocking { f.processor.process(event(eventId = "second", text = "and tomorrow?", conversation = replyIn1)) }

            f.created.size shouldBe 1
            added(f, caseId, 2)
            f.nodes.values.single() shouldBe saved.copy(lastEventId = "second", modified = f.nodes.values.single().modified)
            verify(exactly = 3) { f.conversations.save(any<ChatBridgeConversation>()) }
            f.client.posted.single().eventId shouldBe "second"
            f.client.posted.single().answers.single().answerId shouldBe caseId.toString()
            f.markdown() shouldBe "[Astra] You have 3 missions."
            fake.claimed.get() shouldBe true
        }

        "the claim is published before the message is stored" {
            val (f, caseId, fake) = startedConversation()

            runBlocking { f.processor.process(event(eventId = "second", conversation = replyIn1)) }

            fake.published shouldContainExactly listOf(CaseStatus.PENDING)
            io.mockk.verifyOrder {
                fake.runtime.publishStatus(CaseStatus.PENDING)
                f.caseService.addMessage(caseId, any(), any(), any(), any())
            }
        }

        "the thread flag is on every callback of an event that carried a new thread id, and on none of the others" {
            val f = Fixture()
            f.usersFound = emptyList()
            f.processor.process(event(eventId = "e1", conversation = thread1))
            f.processor.process(event(eventId = "e2", conversation = replyIn1))
            f.processor.process(event(eventId = "e3"))
            f.usersFound = listOf(jane)
            f.processor.process(event(eventId = "e4", tenantId = null, conversation = thread1))
            f.processor.process(event(eventId = "e5", conversation = thread1))
            every { f.caseService.addMessage(any(), any(), any(), any(), any()) } throws IllegalStateException("boom")
            f.processor.process(event(eventId = "e6", conversation = thread1))

            f.client.posted.map { it.eventId to it.thread } shouldContainExactly
                listOf("e1" to true, "e2" to null, "e3" to null, "e4" to true, "e5" to true, "e6" to true)
        }

        "the thread flag is written as true only when set: no null on the wire" {
            val mapper = ObjectMapperConfiguration().jacksonObjectMapper(Jackson2ObjectMapperBuilder())
            val answers = listOf(AnswerCallback.Answer(markdown = "a"))

            mapper.readTree(mapper.writeValueAsString(AnswerCallback(eventId = "e", answers = answers, thread = true)))["thread"].asBoolean() shouldBe true
            mapper.readTree(mapper.writeValueAsString(AnswerCallback(eventId = "e", answers = answers))).has("thread") shouldBe false
        }

        "an event reads its conversation, ignoring unknown fields, and none when absent" {
            val mapper = ObjectMapperConfiguration().jacksonObjectMapper(Jackson2ObjectMapperBuilder())

            val read = mapper.readValue("""{"eventId":"e","conversation":{"channel":"slack","conversationId":"C1","threadId":"t","newThreadId":"n","other":1}}""", ChatBridgeEvent::class.java)
            val none = mapper.readValue("""{"eventId":"e"}""", ChatBridgeEvent::class.java)

            read.conversation shouldBe ChatBridgeEvent.Conversation("slack", "C1", "t", "n")
            none.conversation shouldBe null
        }

        "refusals create no node and answer in the thread of an event that opened one" {
            val f = Fixture()
            f.usersFound = emptyList()

            f.processor.process(event(conversation = thread1))

            f.nodes.size shouldBe 0
            f.markdown() shouldBe texts.accountNotFound
        }

        "an event without a usable conversation starts a case each time and stores nothing" {
            val f = Fixture()

            f.processor.process(event(eventId = "e1", conversation = ChatBridgeEvent.Conversation(channel = "slack")))
            f.processor.process(event(eventId = "e2", conversation = ChatBridgeEvent.Conversation(conversationId = " ")))

            f.created.size shouldBe 2
            f.nodes.size shouldBe 0
        }

        "a conversation of another user or another namespace is another case" {
            val f = Fixture()

            f.processor.process(event(eventId = "e1", conversation = thread1))
            f.processor.process(event(eventId = "e2", conversation = thread1, tenantId = "beta-7"))

            f.created.size shouldBe 2
            f.nodes.size shouldBe 2
        }

        "a case that no longer exists is replaced by a new one, and the node points to it" {
            val (f, caseId, _) = startedConversation()
            f.caseOf = { id -> if (id == caseId) null else Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = CaseStatus.IDLE) }
            f.runtime = null

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.created.size shouldBe 2
            f.nodes.values.single().caseId shouldBe f.created.last().id.toString()
        }

        withData(
            nameFn = { "a case with $it is replaced by a new one, and the old case gets no message" },
            "no write permission for the user", "another namespace",
        ) { reason ->
            val (f, caseId, _) = startedConversation()
            if (reason.startsWith("no write")) {
                f.canWriteCase = false
            } else {
                f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = otherNamespace.id, status = CaseStatus.IDLE) }
            }
            f.runtime = null

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.created.size shouldBe 2
            added(f, caseId, 1)
        }

        withData(
            nameFn = { "a case in $it is reopened and continued" },
            CaseStatus.ERROR, CaseStatus.KILLED,
        ) { status ->
            val (f, caseId, fake) = startedConversation()
            f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = status) }
            f.runtime = null
            every { f.caseService.reopenCase(caseId) } answers {
                f.runtime = fake.runtime
                Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
            }

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            verify(exactly = 1) { f.caseService.reopenCase(caseId) }
            added(f, caseId, 2)
            f.created.size shouldBe 1
            f.markdown() shouldBe "[Astra] You have 3 missions."
        }

        "a reopen that fails, or a turn that fails right after a reopen, gives the cannot-continue text; a failure without reopen gives the error" {
            val (refused, refusedCase, _) = startedConversation()
            refused.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = CaseStatus.KILLED) }
            refused.runtime = null
            every { refused.caseService.reopenCase(any()) } throws IllegalStateException("workspace removed")
            refused.processor.process(event(eventId = "second", conversation = replyIn1))
            refused.markdown() shouldBe texts.cannotContinue
            added(refused, refusedCase, 1)

            val (failing, failingCase, fake) = startedConversation()
            failing.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = CaseStatus.ERROR) }
            fake.status.value = CaseStatus.ERROR
            failing.processor.process(event(eventId = "second", conversation = replyIn1))
            failing.markdown() shouldBe texts.cannotContinue

            val (plain, _, plainFake) = startedConversation()
            plainFake.status.value = CaseStatus.ERROR
            plain.processor.process(event(eventId = "second", conversation = replyIn1))
            plain.markdown() shouldBe texts.error
        }

        withData(
            nameFn = { "a case persisted $it with no live runtime is not continued, and no claim is even tried" },
            CaseStatus.RUNNING, CaseStatus.PENDING,
        ) { status ->
            val (f, caseId, fake) = startedConversation()
            f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = status) }
            f.runtime = null

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.markdown() shouldBe texts.cannotContinue
            added(f, caseId, 1)
            verify(exactly = 0) { f.caseService.getCaseRuntime(any()) }
            verify(exactly = 0) { fake.runtime.claimPending() }
        }

        "a live runtime RUNNING is a normal continuation" {
            val (f, caseId, fake) = startedConversation()
            fake.status.value = CaseStatus.RUNNING

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            added(f, caseId, 2)
        }

        "with a live runtime the persisted case is not read: its namespace and status are the runtime's" {
            val (f, caseId, _) = startedConversation()
            clearMocks(f.caseService, answers = false)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            added(f, caseId, 1)
            verify(exactly = 0) { f.caseService.findById(any(), any()) }
        }

        "a live runtime of another namespace is not continued, whatever the persisted case says" {
            val (f, caseId, _) = startedConversation()
            val foreign = mockk<CaseRuntime> {
                every { id } returns caseId
                every { this@mockk.namespaceId } returns otherNamespace.id
                every { statusFlow } returns MutableStateFlow(CaseStatus.IDLE)
            }
            f.runtime = foreign
            clearMocks(f.caseService, answers = false)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.created.size shouldBe 2
            verify(exactly = 0) { f.caseService.findById(any(), any()) }
        }

        withData(
            nameFn = { "a live runtime that shows a terminal status defers to the persisted case: persisted $it is ${if (it.isTerminal()) "reopened" else "not reopened"}" },
            CaseStatus.ERROR, CaseStatus.RUNNING,
        ) { persisted ->
            val (f, caseId, fake) = startedConversation()
            fake.status.value = CaseStatus.ERROR
            f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = persisted) }

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            verify(exactly = if (persisted.isTerminal()) 1 else 0) { f.caseService.reopenCase(caseId) }
        }

        "the cost pause is asked only when the claim fails" {
            val (f, _, _) = startedConversation()
            clearMocks(f.runCostService, answers = false)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            verify(exactly = 0) { f.runCostService.isPaused(any()) }
        }

        "a message sent while the turn runs is dropped with the busy text, or the cost-limit text when the run is paused" {
            val (f, caseId, fake) = startedConversation()
            fake.claimed.set(true)

            f.processor.process(event(eventId = "second", conversation = replyIn1))
            f.costPaused = true
            f.processor.process(event(eventId = "third", conversation = replyIn1))

            f.client.posted.map { it.answers.single().markdown } shouldContainExactly listOf(texts.busy, texts.costLimit)
            added(f, caseId, 1)
            fake.published.size shouldBe 0
        }

        "a message that finds a confirmation or a choice pending is not sent: the question is posted and the claim released unpublished" {
            val (f, caseId, fake) = startedConversation()
            f.events = { id ->
                turn(id, "x").take(1) +
                    io.whozoss.agentos.sdk.caseEvent.QuestionEvent(
                        namespaceId = namespaceId,
                        caseId = id,
                        agentId = UUID.randomUUID(),
                        agentName = "Astra",
                        question = "Which room?",
                        options = listOf("A", "B"),
                        questionType = io.whozoss.agentos.sdk.caseEvent.QuestionType.SINGLE_CHOICE,
                    )
            }

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.markdown() shouldBe "[Astra] Which room?\n\n- A\n- B\n\n${texts.continueOnWeb}"
            added(f, caseId, 1)
            fake.claimed.get() shouldBe false
            fake.published.size shouldBe 0
        }

        "a free-text question waiting for the user is answered by the message" {
            val (f, caseId, _) = startedConversation()
            val question =
                io.whozoss.agentos.sdk.caseEvent.QuestionEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    agentId = UUID.randomUUID(),
                    agentName = "Astra",
                    question = "Which room?",
                )
            f.events = { id -> turn(id, "x").take(1) + question }
            val answerTo = mutableListOf<UUID?>()
            every { f.caseService.addMessage(any(), any(), any(), captureNullable(answerTo), any()) } returns Unit

            f.processor.process(event(eventId = "second", text = "Room A", conversation = replyIn1))

            answerTo.last() shouldBe question.id
        }

        "an evicted runtime is detected after the claim: released unpublished, tried once more, then the message goes through" {
            val (f, caseId, first) = startedConversation()
            val second = FakeRuntime(caseId)
            f.runtime = second.runtime
            every { f.caseService.getCaseRuntime(caseId) } returnsMany listOf(first.runtime, second.runtime)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            first.claimed.get() shouldBe false
            first.published.size shouldBe 0
            second.published shouldContainExactly listOf(CaseStatus.PENDING)
            added(f, caseId, 2)
        }

        "a runtime evicted twice in a row reads as busy, with no claim left behind" {
            val (f, caseId, first) = startedConversation()
            val live = FakeRuntime(caseId)
            f.runtime = live.runtime

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.markdown() shouldBe texts.busy
            first.claimed.get() shouldBe false
            first.published.size shouldBe 0
            added(f, caseId, 1)
        }

        withData(
            nameFn = { "a failure of the $it between the claim and the stored message releases the claim, tells the user, and lets the next message through" },
            "classification", "publish", "store",
        ) { failing ->
            val (f, caseId, fake) = startedConversation()
            when (failing) {
                "classification" -> every { f.caseEventService.findByParent(any()) } throws IllegalStateException("boom")
                "publish" -> fake.publishFailure = IllegalStateException("boom")
                else -> every { f.caseService.addMessage(any(), any(), any(), any(), any()) } throws IllegalStateException("boom")
            }

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.markdown() shouldBe texts.error
            f.client.posted.single().answers.single().answerId shouldBe caseId.toString()
            fake.claimed.get() shouldBe false
            f.deleted shouldContainExactly emptyList()
            // Published only when the PENDING had been: the release is then written too.
            fake.published shouldBe if (failing == "classification") emptyList() else listOf(CaseStatus.PENDING, CaseStatus.IDLE)
            if (failing == "classification") {
                fake.runtime.claimPending() shouldBe CaseStatus.PENDING
            }
        }

        "two simultaneous first messages of one conversation start one case" {
            val f = Fixture()
            f.runtime = FakeRuntime(UUID.randomUUID()).runtime
            every { f.caseService.getCaseRuntime(any()) } answers { f.runtime!! }
            // The first event stays inside its first node save until the second one has passed its last step before the lock.
            val release = CountDownLatch(1)
            val reachedLock = AtomicInteger()
            val saves = AtomicInteger()
            every { f.agentService.resolveAgentName(any(), any(), any()) } answers {
                reachedLock.incrementAndGet()
                "Astra"
            }
            every { f.conversations.save(any<ChatBridgeConversation>()) } answers {
                if (saves.getAndIncrement() == 0) release.await()
                firstArg<ChatBridgeConversation>().also { f.nodes[it.id] = it }
            }

            runBlocking {
                withTimeout(10_000) {
                    val tasks = listOf("a", "b").map { id -> async(Dispatchers.Default) { f.processor.process(event(eventId = id, conversation = thread1)) } }
                    while (reachedLock.get() < 2) yield()
                    release.countDown()
                    tasks.awaitAll()
                }
            }

            f.created.size shouldBe 1
            f.nodes.size shouldBe 1
            f.client.posted.size shouldBe 2
        }

        "a node that cannot be saved fails the turn with the error text, and the next message starts one case, not two" {
            val f = Fixture()
            every { f.conversations.save(any<ChatBridgeConversation>()) } throws IllegalStateException("neo4j down")

            f.processor.process(event(eventId = "e1", conversation = thread1))

            f.markdown() shouldBe texts.error
            f.deleted shouldContainExactly listOf(f.created.single().id)
            added(f, f.created.single().id, 0)
            every { f.conversations.save(any<ChatBridgeConversation>()) } answers { firstArg<ChatBridgeConversation>().also { f.nodes[it.id] = it } }

            f.processor.process(event(eventId = "e2", conversation = thread1))

            f.created.size shouldBe 2
            f.nodes.values.single().caseId shouldBe f.created.last().id.toString()
            f.markdown(1) shouldBe "[Astra] You have 3 missions."
        }

        "a case that does not store the first message is rolled back, and the same event replayed starts a new case that answers" {
            val f = Fixture()
            f.sendFailure = IllegalStateException("boom")
            f.processor.process(event(eventId = "e1", conversation = thread1))
            f.markdown() shouldBe texts.error
            f.nodes.values.single().lastEventId shouldBe null
            f.sendFailure = null
            f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = CaseStatus.IDLE).takeUnless { f.deleted.contains(id) } }

            f.processor.process(event(eventId = "e1", conversation = thread1))

            f.created.size shouldBe 2
            added(f, f.created.last().id, 1)
            f.nodes.values.single().caseId shouldBe f.created.last().id.toString()
            f.nodes.values.single().lastEventId shouldBe "e1"
            f.markdown(1) shouldBe "[Astra] You have 3 missions."
        }

        "a grant that fails after the node was saved rolls the case back, and the same event replayed starts a new case that answers" {
            val f = Fixture()
            f.grantFailure = IllegalStateException("boom")
            f.processor.process(event(eventId = "e1", conversation = thread1))
            f.markdown() shouldBe texts.error
            f.grantFailure = null
            f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = CaseStatus.IDLE).takeUnless { f.deleted.contains(id) } }

            f.processor.process(event(eventId = "e1", conversation = thread1))

            f.created.size shouldBe 2
            added(f, f.created.last().id, 1)
            f.markdown(1) shouldBe "[Astra] You have 3 missions."
        }

        "the same event replayed after the dedup cache forgot it adds no message and runs no second turn, and gets the reply of its turn" {
            val (f, caseId, _) = startedConversation()
            f.processor.process(event(eventId = "second", conversation = replyIn1))
            added(f, caseId, 2)
            f.processor.seen.clear()

            f.processor.accept(event(eventId = "second", conversation = replyIn1)) shouldBe true

            added(f, caseId, 2)
            f.created.size shouldBe 1
            verify(exactly = 0) { f.caseService.reopenCase(any()) }
            f.client.posted.map { it.eventId } shouldContainExactly listOf("second", "second")
            f.markdown(1) shouldBe "[Astra] You have 3 missions."
        }

        "the first event of a conversation replayed after the dedup cache forgot it adds no message and creates no case" {
            val f = Fixture()
            f.processor.process(event(eventId = "e1", conversation = thread1))
            f.nodes.values.single().lastEventId shouldBe "e1"

            f.processor.process(event(eventId = "e1", conversation = thread1))

            f.created.size shouldBe 1
            added(f, f.created.single().id, 1)
            f.markdown(1) shouldBe "[Astra] You have 3 missions."
        }

        "a replay of the latest event on a case that ended and left no runtime reads its persisted status, and never reopens it" {
            val (f, caseId, _) = startedConversation()
            f.processor.process(event(eventId = "second", conversation = replyIn1))
            f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = CaseStatus.ERROR) }
            f.runtime = null

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            verify(exactly = 0) { f.caseService.reopenCase(any()) }
            added(f, caseId, 2)
            f.markdown(1) shouldBe texts.error
        }

        "an event that is not the latest of its conversation is stored again: the replay guard keeps one id" {
            val (f, caseId, fake) = startedConversation()
            f.processor.process(event(eventId = "second", conversation = replyIn1))
            fake.claimed.set(false)
            f.processor.process(event(eventId = "third", conversation = replyIn1))
            fake.claimed.set(false)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            added(f, caseId, 4)
        }

        "a failed save of the event id after the message was stored does not fail the turn" {
            val (f, caseId, _) = startedConversation()
            every { f.conversations.save(any<ChatBridgeConversation>()) } throws IllegalStateException("neo4j down")

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            added(f, caseId, 2)
            f.markdown() shouldBe "[Astra] You have 3 missions."
        }

        withData(
            nameFn = { "an event dropped as $it is not remembered as stored: its replay, once the case can continue, stores the message and only then is remembered" },
            "busy", "blocked by a pending input", "cannot continue",
        ) { dropped ->
            val (f, caseId, fake) = startedConversation()
            when (dropped) {
                "busy" -> fake.claimed.set(true)
                "blocked by a pending input" ->
                    f.events = { id ->
                        turn(id, "x").take(1) +
                            io.whozoss.agentos.sdk.caseEvent.QuestionEvent(
                                namespaceId = namespaceId,
                                caseId = id,
                                agentId = UUID.randomUUID(),
                                agentName = "Astra",
                                question = "Which room?",
                                options = listOf("A", "B"),
                                questionType = io.whozoss.agentos.sdk.caseEvent.QuestionType.SINGLE_CHOICE,
                            )
                    }
                else -> {
                    f.caseOf = { id -> Case(metadata = EntityMetadata(id = id), namespaceId = namespaceId, status = CaseStatus.RUNNING) }
                    f.runtime = null
                }
            }
            clearMocks(f.conversations, answers = false)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            added(f, caseId, 1)
            verify(exactly = 0) { f.conversations.save(any<ChatBridgeConversation>()) }
            f.nodes.values.single().lastEventId shouldBe "first"

            when (dropped) {
                "busy" -> fake.claimed.set(false)
                "blocked by a pending input" -> f.events = { id -> turn(id, "You have 3 missions.") }
                else -> {
                    f.caseOf = null
                    f.runtime = fake.runtime
                }
            }

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            added(f, caseId, 2)
            f.nodes.values.single().lastEventId shouldBe "second"
            f.markdown(1) shouldBe "[Astra] You have 3 missions."
        }

        "a permission check that misses once is asked again: false then true continues the same case, false then false starts a new one" {
            val (f, caseId, _) = startedConversation()
            every { f.permissionService.hasPermission(any(), EntityType.CASE, any(), Action.WRITE) } returnsMany listOf(false, true)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            f.created.size shouldBe 1
            added(f, caseId, 2)
            verify(exactly = 2) { f.permissionService.hasPermission(any(), EntityType.CASE, caseId.toString(), Action.WRITE) }

            every { f.permissionService.hasPermission(any(), EntityType.CASE, any(), Action.WRITE) } returns false
            f.processor.process(event(eventId = "third", conversation = replyIn1))

            f.created.size shouldBe 2
        }

        "a continued message makes one write-permission check and one read of the event log before its turn and one after" {
            val (f, _, _) = startedConversation()
            clearMocks(f.permissionService, f.caseEventService, answers = false)

            f.processor.process(event(eventId = "second", conversation = replyIn1))

            verify(exactly = 1) { f.permissionService.hasPermission(any(), EntityType.CASE, any(), Action.WRITE) }
            verify(exactly = 2) { f.caseEventService.findByParent(any()) }
        }

        "an enabled bridge that is not configured refuses to start" {
            val f = Fixture(properties = ChatBridgeProperties(enabled = true))

            shouldThrow<IllegalStateException> { f.processor.validateConfiguration() }.message shouldContain "inbound-token"
        }
    })
