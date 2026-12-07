package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agent.AgentSimple
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.agent.SteeringMessage
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import java.util.UUID

/**
 * The inbox of a run (issue #1785): [CaseServiceImpl] makes it reachable through [SteeringInboxes] for the run of an
 * [AgentSimple] only, and closes and forgets it when the run ends, whatever the way.
 */
class CaseServiceSteeringSpec :
    StringSpec({
        timeout = 10_000

        val namespaceId = UUID.randomUUID()
        val userId = UUID.randomUUID()
        val user = Actor(userId.toString(), "Test User", ActorRole.USER)
        val activeUser = User(metadata = EntityMetadata(id = userId), externalId = "ext-1", email = "test@example.com")
        val agentName = "test-agent"
        val agentId = UUID.nameUUIDFromBytes(agentName.toByteArray())

        fun finished(caseId: UUID) = AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName)

        /** [agent], an [AgentSimple] or any other agent, whose run is [body]. */
        fun <A : Agent> scripted(
            agent: A,
            body: (UUID) -> Flow<CaseEvent>,
        ): A {
            every { agent.metadata } returns EntityMetadata(id = agentId)
            every { agent.name } returns agentName
            every { agent.id } returns agentId
            every { agent.llmProvider } returns "test-provider"
            every { agent.llmModel } returns "test-model"
            every { agent.run(any<List<CaseEvent>>(), any()) } answers { body(firstArg<List<CaseEvent>>().first().caseId) }
            return agent
        }

        class Fixture(
            val service: CaseServiceImpl,
            val inboxes: SteeringInboxes,
            /** The execution contexts the agent was resolved with, in order. */
            val contexts: MutableList<AgentExecutionContext>,
        )

        fun fixture(agent: Agent): Fixture {
            val contexts = mutableListOf<AgentExecutionContext>()
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } answers {
                        contexts += secondArg<AgentExecutionContext>()
                        agent
                    }
                }
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns
                        Namespace(metadata = EntityMetadata(id = namespaceId), name = "test-namespace", defaultAgentName = agentName)
                    every { resolveRunCostThreshold(any()) } returns null
                }
            val agentConfigService =
                mockk<AgentConfigService> {
                    every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers {
                        listOf(AgentConfig(namespaceId = firstArg(), name = thirdArg<String?>() ?: agentName))
                    }
                }
            val inboxes = SteeringInboxes()
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = agentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
                    userService =
                        mockk {
                            every { findById(userId) } returns activeUser
                            every { getById(userId) } returns activeUser
                        },
                    namespaceService = namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = mockk<PermissionService>(relaxed = true),
                    promptService = mockk<PromptService>(relaxed = true),
                    caseNamingService = mockk(relaxed = true),
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
                    coroutineContext = Dispatchers.IO,
                    steeringInboxes = inboxes,
                )
            return Fixture(service, inboxes, contexts)
        }

        suspend fun CaseServiceImpl.awaitIdle(caseId: UUID) = withTimeout(5_000) { while (getById(caseId).status != CaseStatus.IDLE) delay(10) }

        fun waiting() = SteeringMessage(UUID.randomUUID(), user, listOf(MessageContent.Text("hello")))

        "the inbox of the run of an AgentSimple is reachable while it runs, for the user of the run, and gone after it" {
            val release = CompletableDeferred<Unit>()
            val seen = CompletableDeferred<SteeringInbox?>()
            lateinit var fixture: Fixture
            fixture =
                fixture(
                    scripted(mockk<AgentSimple>()) { caseId ->
                        flow {
                            seen.complete(fixture.inboxes.find(caseId))
                            release.await()
                            emit(finished(caseId))
                        }
                    },
                )
            try {
                val case = fixture.service.create(Case(namespaceId = namespaceId))
                fixture.service.addMessage(case.id, user, listOf(MessageContent.Text("go")))

                val inbox = withTimeout(5_000) { seen.await() }.shouldNotBeNull()
                inbox.userId shouldBe userId
                // The agent is built with this very inbox.
                fixture.contexts.single().steeringInbox shouldBe inbox
                inbox.offer(waiting()) shouldBe true

                release.complete(Unit)
                fixture.service.awaitIdle(case.id)
                withTimeout(5_000) { while (fixture.inboxes.find(case.id) != null) delay(10) }
                // Closed at the end of the run, which forgets what still waits.
                inbox.offer(waiting()) shouldBe false
            } finally {
                release.complete(Unit)
                fixture.service.shutdown()
            }
        }

        "the inbox of an agent that is not an AgentSimple is never reachable" {
            val release = CompletableDeferred<Unit>()
            val seen = CompletableDeferred<SteeringInbox?>()
            lateinit var fixture: Fixture
            fixture =
                fixture(
                    scripted(mockk<Agent>()) { caseId ->
                        flow {
                            seen.complete(fixture.inboxes.find(caseId))
                            release.await()
                            emit(finished(caseId))
                        }
                    },
                )
            try {
                val case = fixture.service.create(Case(namespaceId = namespaceId))
                fixture.service.addMessage(case.id, user, listOf(MessageContent.Text("go")))

                withTimeout(5_000) { seen.await() }.shouldBeNull()
                release.complete(Unit)
                fixture.service.awaitIdle(case.id)
            } finally {
                release.complete(Unit)
                fixture.service.shutdown()
            }
        }

        "the inbox is closed and forgotten when the agent fails" {
            lateinit var fixture: Fixture
            val seen = CompletableDeferred<SteeringInbox?>()
            fixture =
                fixture(
                    scripted(mockk<AgentSimple>()) { caseId ->
                        flow {
                            seen.complete(fixture.inboxes.find(caseId))
                            error("provider down")
                        }
                    },
                )
            try {
                val case = fixture.service.create(Case(namespaceId = namespaceId))
                fixture.service.addMessage(case.id, user, listOf(MessageContent.Text("go")))

                val inbox = withTimeout(5_000) { seen.await() }.shouldNotBeNull()
                fixture.service.awaitIdle(case.id)
                withTimeout(5_000) { while (fixture.inboxes.find(case.id) != null) delay(10) }
                inbox.offer(waiting()) shouldBe false
            } finally {
                fixture.service.shutdown()
            }
        }

        "the inbox is closed and forgotten when the run is stopped" {
            lateinit var fixture: Fixture
            val seen = CompletableDeferred<SteeringInbox?>()
            fixture =
                fixture(
                    scripted(mockk<AgentSimple>()) { caseId ->
                        flow {
                            seen.complete(fixture.inboxes.find(caseId))
                            awaitCancellation()
                        }
                    },
                )
            try {
                val case = fixture.service.create(Case(namespaceId = namespaceId))
                fixture.service.addMessage(case.id, user, listOf(MessageContent.Text("go")))
                val inbox = withTimeout(5_000) { seen.await() }.shouldNotBeNull()

                fixture.service.interruptCase(case.id)

                fixture.service.awaitIdle(case.id)
                withTimeout(5_000) { while (fixture.inboxes.find(case.id) != null) delay(10) }
                inbox.offer(waiting()) shouldBe false
            } finally {
                fixture.service.shutdown()
            }
        }

        "a later run of the case is not closed by the end of an earlier one" {
            val inboxes = SteeringInboxes()
            val caseId = UUID.randomUUID()
            val earlier = SteeringInbox(userId)
            val later = SteeringInbox(userId)
            inboxes.register(caseId, earlier)
            inboxes.register(caseId, later)

            inboxes.release(caseId, earlier)

            inboxes.find(caseId) shouldBe later
            later.offer(waiting()) shouldBe true
            earlier.offer(waiting()) shouldBe false
        }
    })
