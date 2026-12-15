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
import io.whozoss.agentos.agent.DefaultAgentResolution
import io.whozoss.agentos.agent.DefaultAgentResolver
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRuntime
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.caseFlow.SessionContextKeys
import io.whozoss.agentos.config.ObjectMapperConfiguration
import io.whozoss.agentos.context.UserSessionContextResolver
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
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
import org.springframework.cache.caffeine.CaffeineCache
import tools.jackson.databind.json.JsonMapper
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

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
                    productName = "Whoz",
                    assistantName = "Astra",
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
                    every { grantPermission(any(), any(), any(), any()) } answers { grantFailure?.let { throw it } ?: Unit }
                }
            val namespaceService =
                mockk<NamespaceService> {
                    every { findByExternalId(any()) } answers { namespacesByExternalId[firstArg()] }
                }
            val defaultAgentResolver =
                mockk<DefaultAgentResolver> {
                    every { resolve(any(), any()) } answers {
                        DefaultAgentResolution(configuredName = "Astra", fromNamespace = true, agentName = defaultAgent)
                    }
                }
            val runCostService =
                mockk<RunCostService> {
                    every { isPaused(any()) } answers { costPaused }
                }
            val caseService =
                mockk<CaseService>(relaxed = true) {
                    every { create(any(), any()) } answers {
                        firstArg<Case>().also { created += it }
                    }
                    every { delete(any()) } answers {
                        deleted += firstArg<UUID>()
                        true
                    }
                    every { addMessage(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                        sendFailure?.let { throw it } ?: Unit
                    }
                    every { findActiveRuntime(any()) } answers { runtime }
                    every { findById(any(), any()) } answers {
                        persistedStatus?.let { Case(metadata = EntityMetadata(id = firstArg()), namespaceId = namespaceId, status = it) }
                    }
                }
            val caseEventService =
                mockk<CaseEventService>(relaxed = true) {
                    every { findByParent(any()) } answers { events(firstArg()) }
                }
            val broadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true)
            val processor =
                ChatBridgeEventProcessor(
                    userService = userService,
                    permissionService = permissionService,
                    namespaceService = namespaceService,
                    defaultAgentResolver = defaultAgentResolver,
                    userSessionContextResolver = UserSessionContextResolver(provider),
                    caseService = caseService,
                    caseEventService = caseEventService,
                    runCostService = runCostService,
                    caseListUpdateBroadcaster = broadcaster,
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
        ) = ChatBridgeEvent(
            eventId = eventId,
            type = ChatBridgeEvent.EventType.MESSAGE,
            identity = ChatBridgeEvent.Identity(email = email),
            input = ChatBridgeEvent.Input(type = ChatBridgeEvent.InputType.TEXT, text = text),
            tenant = tenantId?.let { ChatBridgeEvent.Tenant(id = it) },
        )

        "a message of a known user creates a case in the namespace of the tenant, with the raw text, as that user" {
            runTest {
                val f = Fixture()
                val contentSlot = slot<List<MessageContent>>()
                val actorSlot = slot<Actor>()

                f.processor.process(event(text = "What are my missions?"))

                f.created.single().namespaceId shouldBe namespaceId
                verify(exactly = 1) { f.caseService.create(any(), false) }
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

        "the user is given ADMIN on the case, so that it is listed in their conversations, and the list is told" {
            runTest {
                val f = Fixture()

                f.processor.process(event())

                verify(exactly = 1) {
                    f.permissionService.grantPermission(jane.id.toString(), EntityType.CASE, f.created.single().id.toString(), PermissionRelation.ADMIN)
                }
                verify(exactly = 1) { f.broadcaster.publishCaseCreated(namespaceId) }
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
                f.markdown() shouldBe "You have 3 missions."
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
                verify(exactly = 1) { f.broadcaster.publishCaseCreated(namespaceId) }
                verify(exactly = 1) { f.broadcaster.publishCaseCreated(otherNamespace.id) }
                verify(exactly = 1) { f.defaultAgentResolver.resolve(otherNamespace.id, jane.id) }
            }
        }

        "two events create two distinct cases and get two answers" {
            runTest {
                val f = Fixture()
                var next = 0
                every { f.caseService.create(any(), any()) } answers {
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
                verify(exactly = 1) { f.defaultAgentResolver.resolve(namespaceId, jane.id) }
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
                verify(exactly = 0) { unknownTenant.defaultAgentResolver.resolve(any(), any()) }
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
                verify(exactly = 0) { f.caseService.addMessage(any(), any(), any(), any(), any(), any(), any(), any()) }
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
                every { f.caseService.create(any(), any()) } throws IllegalStateException("boom")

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

                f.markdown() shouldBe "You have 3 missions."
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
                    "Which room?\n\nAstra needs your answer to continue. You'll find this conversation in Astra on Whoz.\n" +
                    "Conversation history isn't available in chat yet: each message starts a new conversation.\n" +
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
                val appObjectMapper = ObjectMapperConfiguration().jacksonObjectMapper(JsonMapper.builder().findAndAddModules())
                val contentSlot = slot<List<MessageContent>>()

                f.processor.process(appObjectMapper.readValue(hostile, ChatBridgeEvent::class.java))

                f.created.single().namespaceId shouldBe namespaceId
                verify(exactly = 1) { f.caseService.addMessage(caseId = f.created.single().id, actor = any(), content = capture(contentSlot)) }
                contentSlot.captured shouldBe listOf(MessageContent.Text("What are my missions?"))
                verify(exactly = 0) { f.namespaceService.findByExternalId(not("acme-42")) }
                verify(exactly = 0) { f.defaultAgentResolver.resolve(not(namespaceId), any()) }
                f.client.posted.single().eventId shouldBe "hostile-1"
                f.markdown() shouldBe "You have 3 missions."
            }
        }

        "a runtime already IDLE with its answer when the watch starts posts that answer, once" {
            runTest {
                val f = Fixture()
                f.runtime = mockk { every { statusFlow } returns MutableStateFlow(CaseStatus.IDLE) }

                f.processor.process(event())

                f.client.posted.size shouldBe 1
                f.markdown() shouldBe "You have 3 missions."
                f.client.posted.single().answers.single().answerId shouldBe f.created.single().id.toString()
            }
        }

        "a runtime still CREATED or PENDING when the watch starts is waited for: nothing is posted before it is IDLE, and the answer is read after" {
            listOf(CaseStatus.CREATED, CaseStatus.PENDING).forEach { initial ->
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
                    f.markdown() shouldBe "You have 3 missions."
                }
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

        "an enabled bridge that is not configured refuses to start" {
            val f = Fixture(properties = ChatBridgeProperties(enabled = true))

            shouldThrow<IllegalStateException> { f.processor.validateConfiguration() }.message shouldContain "inbound-token"
        }
    })
