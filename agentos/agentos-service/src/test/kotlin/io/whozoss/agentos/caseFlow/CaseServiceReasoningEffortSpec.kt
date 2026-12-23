package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class CaseServiceReasoningEffortSpec :
    StringSpec({
        timeout = 15_000

        "a run uses the effort of the message that triggers it, and a message without choice does not inherit another's" {
            val fixture = ReasoningEffortFixture()
            try {
                fixture.sendAndAwaitIdle()
                fixture.sendAndAwaitIdle(effort = ReasoningEffort.HIGH)
                fixture.sendAndAwaitIdle()

                fixture.effortsSeenByRuns shouldBe listOf(null, ReasoningEffort.HIGH, null)
                fixture.storedCase().reasoningEffort shouldBe null
            } finally {
                fixture.service.shutdown()
            }
        }

        "the effort of the message wins over the case default, which serves a message without choice" {
            val fixture = ReasoningEffortFixture(caseEffort = ReasoningEffort.LOW)
            try {
                fixture.sendAndAwaitIdle()
                fixture.sendAndAwaitIdle(effort = ReasoningEffort.HIGH)
                fixture.sendAndAwaitIdle()

                fixture.effortsSeenByRuns shouldBe listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.LOW)
                fixture.storedCase().reasoningEffort shouldBe ReasoningEffort.LOW
                fixture.userMessages().map { it.chosenReasoningEffort } shouldBe listOf(null, ReasoningEffort.HIGH, null)
            } finally {
                fixture.service.shutdown()
            }
        }

        "an effort comes only with a new message that starts a turn" {
            val fixture = ReasoningEffortFixture()
            try {
                shouldThrow<BadRequestException> {
                    fixture.postWithoutWaiting(effort = ReasoningEffort.HIGH, mode = CaseMessageMode.HUMAN)
                }
                shouldThrow<BadRequestException> {
                    fixture.postWithoutWaiting(effort = ReasoningEffort.HIGH, answerTo = UUID.randomUUID())
                }
                shouldThrow<BadRequestException> {
                    fixture.postWithoutWaiting(effort = ReasoningEffort.HIGH, rerunOf = UUID.randomUUID())
                }

                fixture.userMessages() shouldBe emptyList()
            } finally {
                fixture.service.shutdown()
            }
        }

        "an addressed message carries its effort to the run" {
            val fixture = ReasoningEffortFixture(caseEffort = ReasoningEffort.LOW)
            try {
                fixture.sendAndAwaitIdle(effort = ReasoningEffort.XHIGH, mode = CaseMessageMode.AGENT, agentName = "effort-agent")

                fixture.effortsSeenByRuns shouldBe listOf(ReasoningEffort.XHIGH)
                fixture.userMessages().map { it.chosenReasoningEffort } shouldBe listOf(ReasoningEffort.XHIGH)
            } finally {
                fixture.service.shutdown()
            }
        }
    })

/** Real [CaseServiceImpl] on in-memory stores; the agent only records the context it is built with. */
private class ReasoningEffortFixture(
    caseEffort: ReasoningEffort? = null,
) {
    private val namespaceId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val agentName = "effort-agent"
    private val agentId = UUID.randomUUID()
    private val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
    val effortsSeenByRuns = CopyOnWriteArrayList<ReasoningEffort?>()
    private val cases = InMemoryCaseRepository()
    private val agents =
        mockk<AgentService> {
            every { resolveAgentName(any(), any(), any()) } returns agentName
            coEvery { findAgentByName(agentName, any(), any()) } answers {
                val context = secondArg<AgentExecutionContext>()
                effortsSeenByRuns.add(context.reasoningEffort)
                object : Agent {
                    override val metadata = EntityMetadata(id = agentId)
                    override val name = agentName
                    override val llmProvider = "deterministic-provider"
                    override val llmModel = "deterministic-model"

                    override fun run(
                        events: List<CaseEvent>,
                        shouldContinue: () -> Boolean,
                    ): Flow<CaseEvent> =
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = checkNotNull(context.caseId),
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                }
            }
        }
    private val user = User(metadata = EntityMetadata(id = userId), externalId = "effort-user", email = "effort@example.test")
    val service =
        CaseServiceImpl(
            agentService = agents,
            agentConfigService =
                mockk<AgentConfigService> {
                    every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns
                        listOf(AgentConfig(namespaceId = namespaceId, name = agentName))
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
                        Namespace(metadata = EntityMetadata(id = namespaceId), name = "effort", defaultAgentName = agentName)
                    every { resolveRunCostThreshold(namespaceId) } returns null
                },
            caseConfig = CaseConfigProperties(),
            permissionService = mockk(relaxed = true),
            promptService = mockk(relaxed = true),
            caseNamingService = mockk(relaxed = true),
            limitsConfig = LimitsConfigProperties(),
            usageRecordService = mockk(relaxed = true),
            usageConfig = UsageConfigProperties(enabled = false),
            caseListUpdateBroadcaster = mockk(relaxed = true),
        )
    private val case = service.create(Case(namespaceId = namespaceId, reasoningEffort = caseEffort))

    fun storedCase(): Case = checkNotNull(service.findById(case.id))

    fun userMessages(): List<MessageEvent> =
        events.findByParent(case.id).filterIsInstance<MessageEvent>().filter { it.actor.role == ActorRole.USER }

    /** Posts a message and does not wait for the run: for the requests that are refused. */
    fun postWithoutWaiting(
        effort: ReasoningEffort? = null,
        mode: CaseMessageMode? = null,
        answerTo: UUID? = null,
        rerunOf: UUID? = null,
    ) = service.addMessage(
        caseId = case.id,
        actor = Actor(userId.toString(), "Effort User", ActorRole.USER),
        content = listOf(MessageContent.Text("hello")),
        answerToEventId = answerTo,
        rerunOf = rerunOf,
        mode = mode,
        reasoningEffort = effort,
    )

    suspend fun sendAndAwaitIdle(
        effort: ReasoningEffort? = null,
        mode: CaseMessageMode? = null,
        agentName: String? = null,
    ) =
        coroutineScope {
            val runtime = service.getCaseRuntime(case.id)
            val idle =
                async(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(8_000) {
                        runtime.events.filterIsInstance<CaseStatusEvent>().first { it.status == CaseStatus.IDLE }
                    }
                }
            runtime.subscriptionCount.first { it >= 1 }
            service.addMessage(
                caseId = case.id,
                actor = Actor(userId.toString(), "Effort User", ActorRole.USER),
                content = listOf(MessageContent.Text("hello")),
                mode = mode,
                agentName = agentName,
                reasoningEffort = effort,
            )
            val idleEvent = idle.await()
            // IDLE is published before run() lets go of the runtime. A message sent in that window finds the run
            // still in flight and is skipped (see CaseServiceImpl.resumeSubCase), so the next wait would only end
            // on its timeout. Wait for the release before the next message.
            withTimeout(8_000) { while (runtime.isRunning()) delay(5) }
            idleEvent
        }
}
