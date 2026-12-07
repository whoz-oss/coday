package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.CaseHandRaiseRegistry
import io.whozoss.agentos.caseEvent.HandRaise
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.api.case.CaseMessageMode
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID

/**
 * What [CaseServiceImpl] does for the room of a case: the observer it wakes or stops, the hands it lowers, the floor
 * it gives. The observer and the registry are the real registry and a mocked observer; the observer's own decisions
 * are [CaseRoomObserverServiceUnitSpec]'s.
 */
class CaseServiceRoomHooksUnitSpec :
    StringSpec({
        timeout = 30_000

        // -------------------------------------------------------------------------
        // Giving the floor
        // -------------------------------------------------------------------------

        "giving the floor stores a message carrying the hand raise, lowers the hand without remembering it, and starts the turn" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                f.raiseHand("qa", "No rollback plan")

                f.awaitIdleAfter { f.service.yieldFloorToAgent(f.case.id, f.actor, "qa", "No rollback plan", "Be brief") }

                val message = f.userMessages().single()
                message.sessionContext shouldBe
                    mapOf(
                        SessionContextKeys.HAND_RAISE to
                            mapOf(
                                "agentName" to "qa",
                                "reason" to "No rollback plan",
                                "invitedBy" to "Benjamin",
                                "instructions" to CaseServiceImpl.HAND_RAISE_INSTRUCTIONS,
                            ),
                    )
                val text = message.content.filterIsInstance<MessageContent.Text>().single().content
                // The reason, written by the observer, stays out of the caller's words.
                text shouldBe "@qa ${CaseServiceImpl.FLOOR_GIVEN_TEXT}\nBe brief"
                f.registry.list(f.case.id) shouldBe emptyList()
                f.registry.dismissedOf(f.case.id) shouldBe emptyList()
                // The turn ran: its end woke the observer, which must not let the agent react to itself.
                verify(exactly = 1) { f.observer.onAgentTurnFinished(f.case.id, "qa") }
            } finally {
                f.service.shutdown()
            }
        }

        "giving the floor while a turn is active is refused with a 409 and leaves the hand up" {
            val f = RoomFixture(invited = listOf("qa", "architect"), holdTurns = true)
            try {
                f.raiseHand("qa", "First point")
                f.raiseHand("architect", "Second point")
                f.service.yieldFloorToAgent(f.case.id, f.actor, "qa", "First point")

                val error = shouldThrow<ResponseStatusException> { f.service.yieldFloorToAgent(f.case.id, f.actor, "architect", "Second point") }

                error.statusCode shouldBe HttpStatus.CONFLICT
                f.registry.list(f.case.id).map { it.agentName } shouldBe listOf("architect")
            } finally {
                f.gate.complete(Unit)
                f.service.shutdown()
            }
        }

        "giving the floor in a terminated case is refused and leaves the hand up" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                f.raiseHand("qa", "Point")
                f.forceStatus(CaseStatus.KILLED)

                shouldThrow<ConflictException> { f.service.yieldFloorToAgent(f.case.id, f.actor, "qa", "Point") }

                f.registry.list(f.case.id).map { it.agentName } shouldBe listOf("qa")
            } finally {
                f.service.shutdown()
            }
        }

        "a turn that fails before it starts leaves the hand up, so that the floor can be given again" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                f.raiseHand("qa", "Point")
                f.failMessageStorage = true

                shouldThrow<RuntimeException> { f.service.yieldFloorToAgent(f.case.id, f.actor, "qa", "Point") }

                f.registry.list(f.case.id).map { it.agentName } shouldBe listOf("qa")
                f.failMessageStorage = false
                f.awaitIdleAfter { f.service.yieldFloorToAgent(f.case.id, f.actor, "qa", "Point") }
                f.registry.list(f.case.id) shouldBe emptyList()
            } finally {
                f.service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // Team messages and the observer
        // -------------------------------------------------------------------------

        "a team message of a member wakes the observer of a case that has invited agents" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("We ship on Friday")), mode = CaseMessageMode.HUMAN)

                verify(exactly = 1) { f.observer.onHumanMessage(f.case.id) }
            } finally {
                f.service.shutdown()
            }
        }

        "a team message in a case without invited agents does not wake the observer" {
            val f = RoomFixture(invited = emptyList())
            try {
                f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("We ship on Friday")), mode = CaseMessageMode.HUMAN)

                verify(exactly = 0) { f.observer.onHumanMessage(any()) }
            } finally {
                f.service.shutdown()
            }
        }

        "a team message of a guest does not wake the observer, but is still posted" {
            val f = RoomFixture(invited = listOf("qa"), guest = true)
            try {
                f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("Hello from outside")), mode = CaseMessageMode.HUMAN)

                verify(exactly = 0) { f.observer.onHumanMessage(any()) }
                f.userMessages().size shouldBe 1
            } finally {
                f.service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // A client cannot pass a message off as a granted floor
        // -------------------------------------------------------------------------

        "a hand raise sent by a client in the session context of a team message is dropped, the rest is kept" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                val spoofed = mapOf(SessionContextKeys.HAND_RAISE to mapOf("agentName" to "qa"), "page" to "home")
                f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("A")), sessionContext = spoofed, mode = CaseMessageMode.HUMAN)
                f.service.addMessage(
                    f.case.id,
                    f.actor,
                    listOf(MessageContent.Text("B")),
                    sessionContext = mapOf(SessionContextKeys.HAND_RAISE to "fake"),
                    mode = CaseMessageMode.HUMAN,
                )

                val stored = f.userMessages().associate { it.content.filterIsInstance<MessageContent.Text>().single().content to it.sessionContext }
                stored["A"] shouldBe mapOf("page" to "home")
                stored["B"] shouldBe null
            } finally {
                f.service.shutdown()
            }
        }

        "a hand raise sent by a client when it addresses an agent, or when it posts a plain message, is dropped" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                val spoofed = mapOf(SessionContextKeys.HAND_RAISE to "fake", "page" to "home")
                f.awaitIdleAfter {
                    f.service.addMessage(
                        f.case.id,
                        f.actor,
                        listOf(MessageContent.Text("@qa hello")),
                        sessionContext = spoofed,
                        mode = CaseMessageMode.AGENT,
                        agentName = "qa",
                    )
                }
                f.awaitIdleAfter {
                    f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("plain")), sessionContext = spoofed)
                }

                f.userMessages().map { it.sessionContext } shouldBe listOf(mapOf("page" to "home"), mapOf("page" to "home"))
            } finally {
                f.service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // Notifications of the events a run stores
        // -------------------------------------------------------------------------

        "storeEvent hands each stored notifiable event to the notifier with the conversation before it, and nothing else" {
            val notifier = mockk<CaseEventNotifier>(relaxed = true)
            val f = RoomFixture(invited = emptyList(), notifier = notifier)
            try {
                f.awaitIdleAfter { f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("hello"))) }

                verify(exactly = 1) {
                    notifier.onStored(
                        match { it is AgentFinishedEvent },
                        match { before -> before.any { it is MessageEvent && it.actor.role == ActorRole.USER } },
                    )
                }
                // A message, a selection, a status: not one of the six events of the notifier.
                verify(exactly = 0) { notifier.onStored(match { it is MessageEvent }, any()) }
                verify(exactly = 0) { notifier.onStored(match { it is CaseStatusEvent }, any()) }
            } finally {
                f.service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // The room does not outlive what it was about
        // -------------------------------------------------------------------------

        "killing a case stops its observer and lowers its hands" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                f.raiseHand("qa", "Point")
                clearMocks(f.observer)

                f.service.killCase(f.case.id)

                verify(exactly = 1) { f.observer.cancel(f.case.id) }
                f.registry.list(f.case.id) shouldBe emptyList()
            } finally {
                f.service.shutdown()
            }
        }

        "deleting a case stops its observer and lowers its hands" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                f.raiseHand("qa", "Point")
                clearMocks(f.observer)

                f.service.delete(f.case.id) shouldBe true

                verify(atLeast = 1) { f.observer.cancel(f.case.id) }
                f.registry.list(f.case.id) shouldBe emptyList()
            } finally {
                f.service.shutdown()
            }
        }

        "rewinding a case stops its observer and lowers its hands, which were about a conversation that is gone" {
            val f = RoomFixture(invited = listOf("qa"))
            try {
                f.awaitIdleAfter { f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("hello"))) }
                f.raiseHand("architect", "Point")
                clearMocks(f.observer)

                f.service.rewindCase(f.case.id, f.userMessages().first().id)

                verify(exactly = 1) { f.observer.cancel(f.case.id) }
                f.registry.list(f.case.id) shouldBe emptyList()
            } finally {
                f.service.shutdown()
            }
        }

        "deleting a message lowers the hands and stops the observer, but keeps the dismissed points" {
            val f = RoomFixture(invited = listOf("qa", "architect"))
            try {
                f.awaitIdleAfter { f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("hello"))) }
                f.raiseHand("architect", "Declined point")
                f.registry.dismiss(f.case.id, "architect")
                f.raiseHand("qa", "Point about hello")
                clearMocks(f.observer)

                f.service.deleteMessage(f.case.id, f.userMessages().first().id, f.actor.id)

                verify(exactly = 1) { f.observer.cancel(f.case.id) }
                f.registry.list(f.case.id) shouldBe emptyList()
                f.registry.dismissedOf(f.case.id).map { it.agentName } shouldBe listOf("architect")
            } finally {
                f.service.shutdown()
            }
        }

        "an idle runtime evicted without subscribers takes its room with it" {
            val f = RoomFixture(invited = listOf("qa"), config = CaseConfigProperties(idleEvictionGraceMs = 100))
            try {
                f.raiseHand("architect", "Point")

                f.awaitIdleAfter { f.service.addMessage(f.case.id, f.actor, listOf(MessageContent.Text("hello"))) }

                withTimeout(8_000) { while (f.service.findActiveRuntime(f.case.id) != null) delay(20) }
                f.registry.list(f.case.id) shouldBe emptyList()
                verify(atLeast = 1) { f.observer.cancel(f.case.id) }
            } finally {
                f.service.shutdown()
            }
        }
    })

/**
 * A real [CaseServiceImpl] on in-memory stores, with the real registry and a mocked observer. Its agents answer at
 * once, or when [gate] opens with [holdTurns], so that a turn can be kept active.
 */
private class RoomFixture(
    invited: List<String>,
    guest: Boolean = false,
    config: CaseConfigProperties = CaseConfigProperties(),
    holdTurns: Boolean = false,
    notifier: CaseEventNotifier? = null,
) {
    private val namespaceId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val agentNames = listOf("qa", "architect")
    private val cases = InMemoryCaseRepository()
    private val events = spyk(CaseEventServiceImpl(InMemoryCaseEventRepository()))
    private val user = User(metadata = EntityMetadata(id = userId), externalId = "room-user", email = "room@example.test")

    val gate = CompletableDeferred<Unit>().also { if (!holdTurns) it.complete(Unit) }

    @Volatile var failMessageStorage = false
    val registry = CaseHandRaiseRegistry()
    val observer: CaseRoomObserverService = mockk(relaxed = true)
    val actor = Actor(userId.toString(), "Benjamin", ActorRole.USER)

    init {
        every { events.create(any()) } answers {
            if (failMessageStorage && firstArg<CaseEvent>() is MessageEvent) throw RuntimeException("disk full")
            callOriginal()
        }
    }

    private fun agent(
        agentName: String,
        context: AgentExecutionContext,
    ) = object : Agent {
        override val metadata = EntityMetadata(id = UUID.nameUUIDFromBytes(agentName.toByteArray()))
        override val name = agentName
        override val llmProvider = "deterministic-provider"
        override val llmModel = "deterministic-model"

        override fun run(
            events: List<CaseEvent>,
            shouldContinue: () -> Boolean,
        ): Flow<CaseEvent> =
            flow {
                gate.await()
                emit(
                    AgentFinishedEvent(
                        namespaceId = namespaceId,
                        caseId = checkNotNull(context.caseId),
                        agentId = metadata.id,
                        agentName = agentName,
                    ),
                )
            }
    }

    val service =
        CaseServiceImpl(
            agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns "qa"
                    coEvery { findAgentByName(any(), any(), any()) } answers { agent(firstArg<String>(), secondArg<AgentExecutionContext>()) }
                },
            agentConfigService =
                mockk<AgentConfigService> {
                    every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers {
                        val prefix = thirdArg<String?>()
                        agentNames.filter { prefix == null || it.startsWith(prefix, ignoreCase = true) }
                            .map { AgentConfig(namespaceId = namespaceId, name = it) }
                    }
                },
            agentConfigProperties = AgentConfigProperties(),
            caseRepository = cases,
            caseEventService = events,
            userService =
                mockk<UserService> {
                    every { findById(userId) } returns user
                    every { getById(userId) } returns user
                },
            namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns
                        Namespace(metadata = EntityMetadata(id = namespaceId), name = "room", defaultAgentName = "qa")
                    every { resolveRunCostThreshold(namespaceId) } returns null
                },
            caseConfig = config,
            permissionService = mockk(relaxed = true),
            promptService = mockk(relaxed = true),
            caseNamingService = mockk(relaxed = true),
            limitsConfig = LimitsConfigProperties(),
            usageRecordService = mockk(relaxed = true),
            usageConfig = UsageConfigProperties(enabled = false),
            caseListUpdateBroadcaster = mockk(relaxed = true),
            handRaiseRegistry = registry,
            roomObserverService = observer,
            caseGuestPolicy = mockk { every { isGuest(userId, any()) } returns guest },
            caseEventNotifier = notifier,
        )

    val case: Case = service.create(Case(namespaceId = namespaceId, invitedAgentNames = invited))

    fun raiseHand(
        agentName: String,
        reason: String,
    ) = registry.replaceAll(case.id, registry.list(case.id) + HandRaise(agentName, reason, Instant.parse("2026-01-01T10:00:00Z")))

    /** Write a status straight to the store, as a Kill landing between two reads would. */
    fun forceStatus(status: CaseStatus) {
        cases.save(checkNotNull(service.findById(case.id)).copy(status = status))
    }

    /** The messages people posted in the case, as persisted. */
    fun userMessages(): List<MessageEvent> =
        events.findByParent(case.id).filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.USER }

    /** Runs [action], which starts a turn, and returns once that turn is over and the runtime is free again. */
    suspend fun awaitIdleAfter(action: () -> Unit) =
        coroutineScope {
            val runtime = service.getCaseRuntime(case.id)
            val idle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(8_000) { runtime.events.filterIsInstance<CaseStatusEvent>().first { it.status == CaseStatus.IDLE } }
                }
            runtime.subscriptionCount.first { it >= 1 }
            action()
            idle.await()
            // IDLE is published before run() lets go of the runtime: a message sent in that window would be skipped.
            withTimeout(8_000) { while (runtime.isRunning()) delay(5) }
        }
}
