package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.Called
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.delegation.DelegationTool
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.PromptResolutionException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.CaseResourceBinding
import io.whozoss.agentos.git.CaseResourceStatus
import io.whozoss.agentos.git.CaseWorkspace
import io.whozoss.agentos.git.CaseWorkspaceResolver
import io.whozoss.agentos.git.GitCaseLaunchGate
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.git.InMemoryCaseResourceBindingService
import io.whozoss.agentos.git.WorkspaceLifecycleLocks
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.Prompt
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageDeletedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.caseEvent.ThinkingEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.usage.LlmUsage
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.RunCostService
import io.whozoss.agentos.usage.UsageOutcome
import io.whozoss.agentos.usage.UsageRecordService
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.springframework.dao.OptimisticLockingFailureException
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Suspends until [runtime]'s SSE flow has at least [count] active subscribers.
 *
 * [CaseRuntime] delegates [CaseEventEmitter] to [DefaultCaseEventEmitter], which
 * implements [CaseEventEmitter.subscriptionCount]. The delegation propagates the
 * property automatically, so [runtime.subscriptionCount] is safe to call here.
 * This is race-free: [subscriptionCount] is updated synchronously on each subscribe.
 */
private suspend fun awaitSubscribers(
    runtime: CaseRuntime,
    count: Int = 1,
) {
    runtime.subscriptionCount.first { it >= count }
}

/**
 * Integration tests for [CaseServiceImpl].
 *
 * These tests wire [CaseServiceImpl] with real in-memory repositories so that the
 * full execution path is exercised:
 *
 *   addMessage
 *     → CaseRuntime.addUserMessage  (stores MessageEvent + AgentSelectedEvent)
 *     → CaseRuntime.run             (loop starts)
 *       → processNextStep sees AgentSelectedEvent → stores AgentRunningEvent
 *       → processNextStep sees AgentRunningEvent  → calls runAgent callback
 *         → CaseServiceImpl.runAgent collects agent flow
 *           → pushes AgentFinishedEvent into the runtime's event list  ← the bug was here
 *       → processNextStep sees AgentFinishedEvent → sets stopRequested → loop exits
 *
 * The [CaseRuntimeSpec] unit tests exercise [CaseRuntime] in isolation with a mock
 * runAgent that calls pushEvents directly. These service-level tests catch regressions
 * in [CaseServiceImpl.runAgent] itself — specifically that it pushes agent-produced
 * events back into the runtime so the loop can terminate.
 */
class CaseServiceImplSpec :
    StringSpec({
        timeout = 10_000

        val namespaceId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val userActor = Actor(id = userId.toString(), displayName = "Test User", role = ActorRole.USER)
        val activeUser =
            User(
                metadata = EntityMetadata(id = userId),
                externalId = "ext-1",
                email = "test@example.com",
            )
        val agentName = "test-agent"
        val agentId: UUID = UUID.nameUUIDFromBytes(agentName.toByteArray())

        /**
         * Launches a coroutine that subscribes to the runtime's SSE flow and resolves
         * once a [CaseStatusEvent] with one of [targetStatuses] is observed. Returns the
         * [Job] so callers can `join()` after triggering the action.
         *
         * The subscription is established *before* the caller triggers any action, which
         * avoids the race inherent to a hot [SharedFlow] with `replay = 0`: events emitted
         * before the subscriber registers would otherwise be missed.
         *
         * Usage:
         * ```kotlin
         * val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
         * service.addMessage(...)   // trigger the action
         * awaiter.join()            // wait for the expected status
         * ```
         */
        fun CoroutineScope.expectCaseStatus(
            runtime: CaseRuntime,
            vararg targetStatuses: CaseStatus,
        ): Job =
            launch {
                withTimeout(8_000) {
                    runtime.events
                        .filterIsInstance<CaseStatusEvent>()
                        .first { it.status in targetStatuses }
                }
            }

        /**
         * Suspends until [CaseRuntime.isRunning] returns false, yielding the coroutine
         * between each check so the background run() coroutine can make progress.
         */
        suspend fun awaitNotRunning(runtime: CaseRuntime) {
            while (runtime.isRunning()) delay(10)
        }

        /** Build a mock Agent that immediately emits AgentFinishedEvent. */
        fun finishingAgent(): Agent =
            mockk<Agent> {
                every { metadata } returns EntityMetadata(id = agentId)
                every { name } returns agentName
                every { id } returns agentId
                every { llmProvider } returns "test-provider"
                every { llmModel } returns "test-model"
                every { run(any<List<CaseEvent>>(), any()) } answers {
                    val caseId = firstArg<List<CaseEvent>>().first().caseId
                    flow {
                        emit(
                            AgentFinishedEvent(
                                namespaceId = namespaceId,
                                caseId = caseId,
                                agentId = agentId,
                                agentName = agentName,
                            ),
                        )
                    }
                }
            }

        /**
         * [AgentConfigService] mock that authorizes any agent name — Neo4j not available in unit tests.
         * Returns a list containing every agent name used across this spec so that
         * [isAgentAuthorized] always passes regardless of which agent is targeted.
         */
        val allowAllAgentConfigService: AgentConfigService =
            mockk {
                every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers {
                    val ns = firstArg<UUID>()
                    val name = thirdArg<String?>()
                    if (name != null) listOf(AgentConfig(namespaceId = ns, name = name)) else emptyList()
                }
            }

        beforeTest {
            clearMocks(allowAllAgentConfigService, answers = false)
        }

        /** No-op naming service — tests do not exercise automatic case naming. */
        val noOpCaseNamingService: CaseNamingService = mockk(relaxed = true)

        val permissionService: PermissionService = mockk(relaxed = true)
        val promptServiceMock: PromptService = mockk(relaxed = true)
        val caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true)

        /** Build a fully-wired [CaseServiceImpl] backed by in-memory repositories. */
        fun buildService(
            agent: Agent = finishingAgent(),
            userService: UserService =
                mockk {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                },
            defaultAgentName: String? = agentName,
            environmentAgentName: String? = null,
            agentConfigService: AgentConfigService = allowAllAgentConfigService,
            idleEvictionGraceMs: Long = 5_000L,
            usageRecordRepository: InMemoryUsageRecordRepository = InMemoryUsageRecordRepository(),
            usageConfig: UsageConfigProperties = UsageConfigProperties(),
            caseRepository: CaseRepository = InMemoryCaseRepository(),
            caseEventService: CaseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
            caseLaunchGate: CaseLaunchGate? = null,
            caseWorkspaceProvisioning: CaseWorkspaceProvisioning? = null,
            runCostService: RunCostService? = null,
            agentService: AgentService =
                mockk {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns agent
                },
            coroutineContext: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
            namespaceRunCostThreshold: Double? = null,
            aiModelService: io.whozoss.agentos.aiModel.AiModelService? = null,
            promptService: PromptService = promptServiceMock,
        ): CaseServiceImpl {
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = defaultAgentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(any()) } returns namespaceRunCostThreshold
                }
            return CaseServiceImpl(
                agentService = agentService,
                agentConfigService = agentConfigService,
                agentConfigProperties = AgentConfigProperties(agentName = environmentAgentName),
                caseRepository = caseRepository,
                caseEventService = caseEventService,
                userService = userService,
                namespaceService = namespaceService,
                caseConfig = CaseConfigProperties(idleEvictionGraceMs = idleEvictionGraceMs),
                limitsConfig = LimitsConfigProperties(),
                permissionService = permissionService,
                promptService = promptService,
                caseNamingService = noOpCaseNamingService,
                usageRecordService = UsageRecordServiceImpl(usageRecordRepository),
                usageConfig = usageConfig,
                caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                caseLaunchGate = caseLaunchGate,
                caseWorkspaceProvisioning = caseWorkspaceProvisioning,
                runCostService = runCostService,
                aiModelService = aiModelService,
                coroutineContext = coroutineContext,
            )
        }

        listOf(false, true).forEach { gated ->
            listOf(CaseStatus.KILLED, CaseStatus.ERROR).forEach { terminal ->
                "explicit messages reject $terminal without writes gated=$gated" {
                    val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                    val gate = if (gated) mockk<CaseLaunchGate>(relaxed = true) else null
                    val service =
                        buildService(
                            caseEventService = events,
                            caseLaunchGate = gate,
                            coroutineContext = StandardTestDispatcher(),
                        )
                    try {
                        val case = service.create(Case(namespaceId = namespaceId, status = terminal))
                        val before = events.findByParent(case.id)
                        listOf(
                            io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                            io.whozoss.agentos.sdk.api.case.CaseMessageMode.HUMAN,
                        ).forEach { mode ->
                            shouldThrow<org.springframework.web.server.ResponseStatusException> {
                                service.addMessage(
                                    case.id,
                                    userActor,
                                    listOf(MessageContent.Text("Do not reopen")),
                                    mode = mode,
                                    agentName =
                                        agentName.takeIf {
                                            mode ==
                                                io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT
                                        },
                                )
                            }.statusCode.value() shouldBe 409
                        }
                        service.getById(case.id).status shouldBe terminal
                        events.findByParent(case.id) shouldBe before
                        service.getCaseRuntime(case.id).claimPending().shouldBeNull()
                    } finally {
                        service.shutdown()
                    }
                }
            }
        }

        listOf(false, true).forEach { gated ->
            listOf(false, true).forEach { kill ->
                "cancellation during explicit message persistence prevents launch gated=$gated kill=$kill" {
                    val realEvents = CaseEventServiceImpl(InMemoryCaseEventRepository())
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val finished = CountDownLatch(1)
                    var failure: Throwable? = null
                    val executions = AtomicInteger()
                    val agent = finishingAgent()
                    every { agent.run(any<List<CaseEvent>>(), any()) } answers {
                        executions.incrementAndGet()
                        val id = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = id,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                    val events =
                        mockk<CaseEventService> {
                            every { findByParent(any()) } answers { realEvents.findByParent(firstArg()) }
                            every { create(any()) } answers {
                                val event = firstArg<CaseEvent>()
                                if (event is MessageEvent) {
                                    entered.countDown()
                                    check(release.await(5, TimeUnit.SECONDS))
                                }
                                realEvents.create(event)
                            }
                        }
                    val gate =
                        if (gated) {
                            mockk<CaseLaunchGate> {
                                every { requireAccepting(any()) } just Runs
                                every { launchDecision(any()) } returns LaunchDecision.Admit
                                every { withAdmission(any(), any(), any<() -> Unit>()) } answers {
                                    thirdArg<() -> Unit>().invoke()
                                    true
                                }
                                every { keepOpenOnShutdown(any()) } returns false
                            }
                        } else {
                            null
                        }
                    val service = buildService(agent = agent, caseEventService = events, caseLaunchGate = gate)
                    try {
                        val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                        val runtime = service.getCaseRuntime(case.id)
                        thread(isDaemon = true) {
                            try {
                                service.addMessage(
                                    case.id,
                                    userActor,
                                    listOf(MessageContent.Text("cancel me")),
                                    mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                                    agentName = agentName,
                                )
                            } catch (e: Throwable) {
                                failure = e
                            } finally {
                                finished.countDown()
                            }
                        }
                        entered.await(5, TimeUnit.SECONDS) shouldBe true
                        if (kill) service.killCase(case.id) else service.interruptCase(case.id)
                        val statusEventsAtCancellation =
                            realEvents.findByParent(case.id).filterIsInstance<CaseStatusEvent>().size
                        release.countDown()
                        finished.await(5, TimeUnit.SECONDS) shouldBe true
                        failure.shouldBeNull()
                        delay(100)
                        executions.get() shouldBe 0
                        realEvents.findByParent(case.id).filterIsInstance<AgentSelectedEvent>() shouldHaveSize 0
                        realEvents
                            .findByParent(case.id)
                            .filterIsInstance<CaseStatusEvent>()
                            .size shouldBe statusEventsAtCancellation
                        service.getById(case.id).status shouldBe if (kill) CaseStatus.KILLED else CaseStatus.IDLE
                        runtime.isRunning() shouldBe false
                    } finally {
                        release.countDown()
                        service.shutdown()
                    }
                }
            }
        }

        listOf(false, true).forEach { kill ->
            "cancelled explicit admission cannot overwrite status after blocked PENDING save kill=$kill" {
                val repository = spyk(InMemoryCaseRepository())
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val finished = CountDownLatch(1)
                val blockOnce = AtomicBoolean(true)
                every { repository.save(any()) } answers {
                    val candidate = firstArg<Case>()
                    if (candidate.status == CaseStatus.PENDING && blockOnce.compareAndSet(true, false)) {
                        val before = repository.findById(candidate.id)
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        if (repository.findById(candidate.id) != before) {
                            throw OptimisticLockingFailureException("Concurrent lifecycle status write")
                        }
                    }
                    callOriginal()
                }
                val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val service = buildService(caseRepository = repository, caseEventService = events)
                var failure: Throwable? = null
                try {
                    val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                    thread(isDaemon = true) {
                        try {
                            service.addMessage(
                                case.id,
                                userActor,
                                listOf(MessageContent.Text("cancel me")),
                                mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                                agentName = agentName,
                            )
                        } catch (e: Throwable) {
                            failure = e
                        } finally {
                            finished.countDown()
                        }
                    }
                    entered.await(5, TimeUnit.SECONDS) shouldBe true
                    if (kill) service.killCase(case.id) else service.interruptCase(case.id)
                    val statuses = events.findByParent(case.id).filterIsInstance<CaseStatusEvent>()
                    release.countDown()
                    finished.await(5, TimeUnit.SECONDS) shouldBe true
                    failure.shouldBeNull()
                    service.getById(case.id).status shouldBe if (kill) CaseStatus.KILLED else CaseStatus.IDLE
                    events.findByParent(case.id).filterIsInstance<CaseStatusEvent>() shouldBe statuses
                    events.findByParent(case.id).filterIsInstance<MessageEvent>() shouldHaveSize 0
                } finally {
                    release.countDown()
                    service.shutdown()
                }
            }
        }

        listOf(false, true).forEach { gated ->
            listOf(false, true).forEach { kill ->
                "cancelled explicit dispatched launch cannot execute and Stop permits retry gated=$gated kill=$kill" {
                    runTest {
                        val executions = AtomicInteger()
                        val agent = finishingAgent()
                        every { agent.run(any<List<CaseEvent>>(), any()) } answers {
                            executions.incrementAndGet()
                            val id = firstArg<List<CaseEvent>>().first().caseId
                            flow {
                                emit(
                                    AgentFinishedEvent(
                                        namespaceId = namespaceId,
                                        caseId = id,
                                        agentId = agentId,
                                        agentName = agentName,
                                    ),
                                )
                            }
                        }
                        val gate =
                            if (gated) {
                                mockk<CaseLaunchGate> {
                                    every { requireAccepting(any()) } just Runs
                                    every { launchDecision(any()) } returns LaunchDecision.Admit
                                    every {
                                        withAdmission(
                                            any(),
                                            any(),
                                            any<() -> Unit>(),
                                        )
                                    } answers { thirdArg<() -> Unit>().invoke() }
                                    every { keepOpenOnShutdown(any()) } returns false
                                }
                            } else {
                                null
                            }
                        val service =
                            buildService(
                                agent = agent,
                                caseLaunchGate = gate,
                                coroutineContext = StandardTestDispatcher(testScheduler),
                            )
                        try {
                            val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                            service.addMessage(
                                case.id,
                                userActor,
                                listOf(MessageContent.Text("cancel queued")),
                                mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                                agentName = agentName,
                            )
                            if (kill) service.killCase(case.id) else service.interruptCase(case.id)
                            testScheduler.runCurrent()
                            executions.get() shouldBe 0
                            service.getById(case.id).status shouldBe if (kill) CaseStatus.KILLED else CaseStatus.IDLE
                            if (!kill) {
                                service.addMessage(
                                    case.id,
                                    userActor,
                                    listOf(MessageContent.Text("fresh invocation")),
                                    mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                                    agentName = agentName,
                                )
                                testScheduler.runCurrent()
                                executions.get() shouldBe 1
                                service.getById(case.id).status shouldBe CaseStatus.IDLE
                            }
                        } finally {
                            service.shutdown()
                        }
                    }
                }
            }
        }

        "failed explicit message persistence releases admission for retry" {
            val repository = InMemoryCaseEventRepository()
            val realEvents = CaseEventServiceImpl(repository)
            var fail = true
            val events =
                mockk<CaseEventService> {
                    every { findByParent(any()) } answers { realEvents.findByParent(firstArg()) }
                    every { create(any()) } answers {
                        val event = firstArg<CaseEvent>()
                        if (fail && event is MessageEvent) throw IllegalStateException("storage unavailable")
                        realEvents.create(event)
                    }
                }
            val service = buildService(caseEventService = events, coroutineContext = StandardTestDispatcher())
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                shouldThrow<IllegalStateException> {
                    service.addMessage(
                        case.id,
                        userActor,
                        listOf(MessageContent.Text("First")),
                        mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                        agentName = agentName,
                    )
                }
                service.getCaseRuntime(case.id).statusFlow.value shouldBe CaseStatus.IDLE
                fail = false
                service.addMessage(
                    case.id,
                    userActor,
                    listOf(MessageContent.Text("Retry")),
                    mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                    agentName = agentName,
                )
                realEvents.findByParent(case.id).filterIsInstance<MessageEvent>() shouldHaveSize 1
            } finally {
                service.shutdown()
            }
        }

        "second explicit invocation is rejected while first is admitted but not running" {
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(caseEventService = events, coroutineContext = StandardTestDispatcher())
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                val ai = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT
                service.addMessage(
                    case.id,
                    userActor,
                    listOf(MessageContent.Text("First")),
                    mode = ai,
                    agentName = agentName,
                )
                shouldThrow<org.springframework.web.server.ResponseStatusException> {
                    service.addMessage(
                        case.id,
                        userActor,
                        listOf(MessageContent.Text("Second")),
                        mode = ai,
                        agentName = agentName,
                    )
                }.statusCode.value() shouldBe 409
                service.addMessage(
                    case.id,
                    userActor,
                    listOf(MessageContent.Text("Discussion during admission")),
                    mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.HUMAN,
                )
                events.findByParent(case.id).filterIsInstance<MessageEvent>() shouldHaveSize 2
            } finally {
                service.shutdown()
            }
        }

        "explicit modes reject inconsistent payloads without storing messages" {
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(caseEventService = events, coroutineContext = StandardTestDispatcher())
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                val human = io.whozoss.agentos.sdk.api.case.CaseMessageMode.HUMAN
                val ai = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT
                listOf(
                    Triple(human, agentName, null),
                    Triple(human, null, UUID.randomUUID()),
                    Triple(ai, null, null),
                    Triple(ai, " ", null),
                    Triple(ai, agentName, UUID.randomUUID()),
                    Triple(null, agentName, null),
                ).forEach { (mode, target, answer) ->
                    shouldThrow<org.springframework.web.server.ResponseStatusException> {
                        service.addMessage(
                            case.id,
                            userActor,
                            listOf(MessageContent.Text("hello")),
                            answerToEventId = answer,
                            mode = mode,
                            agentName = target,
                        )
                    }.statusCode.value() shouldBe 400
                }
                shouldThrow<org.springframework.web.server.ResponseStatusException> {
                    service.addMessage(
                        case.id,
                        userActor,
                        listOf(MessageContent.Text("@other hello")),
                        mode = ai,
                        agentName = agentName,
                    )
                }.statusCode.value() shouldBe 400
                events.findByParent(case.id) shouldHaveSize 0
            } finally {
                service.shutdown()
            }
        }

        "AGENT mode selects the exact addressed target and sees previous team discussion" {
            val selected = "exact-agent"
            val agent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = UUID.randomUUID())
                    every { name } returns selected
                    every { id } returns metadata.id
                    every { llmProvider } returns "test"
                    every { llmModel } returns "test"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val history = firstArg<List<CaseEvent>>()
                        history.filterIsInstance<MessageEvent>().map { it.content } shouldBe
                            listOf(
                                listOf(MessageContent.Text("Team decision")),
                                listOf(MessageContent.Text("Please act")),
                            )
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = history.first().caseId,
                                    agentId = UUID.randomUUID(),
                                    agentName = selected,
                                ),
                            )
                        }
                    }
                }
            val agents =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(selected, any(), any()) } returns agent
                }
            val service = buildService(agentService = agents)
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                service.addMessage(
                    case.id,
                    userActor,
                    listOf(MessageContent.Text("Team decision")),
                    mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.HUMAN,
                )
                val runtime = service.getCaseRuntime(case.id)
                val awaiter = expectCaseStatus(runtime, CaseStatus.IDLE)
                awaitSubscribers(runtime)
                service.addMessage(
                    case.id,
                    userActor,
                    listOf(MessageContent.Text("Please act")),
                    mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                    agentName = selected,
                )
                awaiter.join()
                io.mockk.coVerify(exactly = 1) { agents.findAgentByName(selected, any(), any()) }
            } finally {
                service.shutdown()
            }
        }

        "AGENT mode rejects unavailable target before writing instead of falling back" {
            val configs =
                mockk<AgentConfigService> {
                    every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns emptyList()
                }
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service =
                buildService(
                    agentConfigService = configs,
                    caseEventService = events,
                    coroutineContext = StandardTestDispatcher(),
                )
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                val error =
                    shouldThrow<org.springframework.web.server.ResponseStatusException> {
                        service.addMessage(
                            case.id,
                            userActor,
                            listOf(MessageContent.Text("@missing help")),
                            mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT,
                            agentName = "missing",
                        )
                    }
                error.statusCode.value() shouldBe 400
                events.findByParent(case.id) shouldHaveSize 0
            } finally {
                service.shutdown()
            }
        }

        "AGENT mode picks the namespace agent when a platform agent has the same name" {
            val platformConfig = AgentConfig(namespaceId = null, name = agentName)
            val namespaceConfig = AgentConfig(namespaceId = namespaceId, name = agentName)
            val configs = mockk<AgentConfigService> {
                every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns
                    listOf(platformConfig, namespaceConfig)
            }
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(agentConfigService = configs, caseEventService = events)
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                val runtime = service.getCaseRuntime(case.id)
                val awaiter = expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
                awaitSubscribers(runtime)
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("@$agentName hello")),
                    mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT, agentName = agentName)
                awaiter.join()
                events.findByParent(case.id).filterIsInstance<AgentSelectedEvent>().single().agentId shouldBe
                    namespaceConfig.id
                service.getById(case.id).status shouldBe CaseStatus.IDLE
            } finally { service.shutdown() }
        }

        "AGENT mode still rejects two agents of the same level with the same name" {
            val configs = mockk<AgentConfigService> {
                every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns
                    listOf(
                        AgentConfig(namespaceId = namespaceId, name = agentName),
                        AgentConfig(namespaceId = namespaceId, name = agentName),
                    )
            }
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(agentConfigService = configs, caseEventService = events,
                coroutineContext = StandardTestDispatcher())
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team"))
                shouldThrow<org.springframework.web.server.ResponseStatusException> {
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("@$agentName help")),
                        mode = io.whozoss.agentos.sdk.api.case.CaseMessageMode.AGENT, agentName = agentName)
                }.statusCode.value() shouldBe 400
                events.findByParent(case.id) shouldHaveSize 0
            } finally { service.shutdown() }
        }

        "HUMAN transport stores and broadcasts discussion without selecting or launching AI" {
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val users =
                mockk<UserService> {
                    every { getCurrentUser() } returns activeUser
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val dispatcher = StandardTestDispatcher()
            val service = buildService(caseEventService = events, userService = users, coroutineContext = dispatcher)
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "Team chat"))
                val runtime = service.getCaseRuntime(case.id)
                val controller =
                    CaseController(
                        service,
                        events,
                        mockk(relaxed = true),
                        users,
                        permissionService,
                        mockk(relaxed = true),
                        NoOpCaseReadService(),
                        caseListUpdateBroadcaster,
                    )
                val request =
                    jacksonObjectMapper().readValue(
                        """{"content":"@test-agent /prompt is just discussion", "mode":"HUMAN"}""",
                        io.whozoss.agentos.sdk.api.case.AddMessageRequest::class.java,
                    )
                val received = mutableListOf<CaseEvent>()
                val subscriber = launch { runtime.events.collect { received.add(it) } }
                awaitSubscribers(runtime)
                controller.addMessage(case.id, request)
                delay(100)
                subscriber.cancel()
                val stored = events.findByParent(case.id)
                stored
                    .filterIsInstance<MessageEvent>()
                    .single()
                    .actor.id shouldBe userId.toString()
                stored.filterIsInstance<AgentSelectedEvent>() shouldHaveSize 0
                received.filterIsInstance<MessageEvent>() shouldHaveSize 1
                runtime.statusFlow.value shouldBe CaseStatus.CREATED
                verify(exactly = 0) { promptServiceMock.findEffective(any(), any()) }
            } finally {
                service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // Launch gate: installed only with Git workspaces; without it runs start at once
        // -------------------------------------------------------------------------

        /** A gate that holds runs back until [open] is set, as a workspace being prepared does. */
        class TestLaunchGate : CaseLaunchGate {
            var open: Boolean = false

            override fun launchDecision(caseId: UUID): LaunchDecision =
                if (open) LaunchDecision.Admit else LaunchDecision.Wait("workspace not ready")
        }

        fun gitGate(
            repository: CaseRepository,
            bindings: InMemoryCaseResourceBindingService,
        ): GitCaseLaunchGate =
            GitCaseLaunchGate(
                CaseWorkspaceResolver(
                    repository,
                    bindings,
                    ExchangeStorageService(
                        ExchangeStorageConfigProperties(mountRoot = "/tmp/runtime-exchange-tests"),
                        listOf(GitMetadataEntries()),
                    ),
                ),
                repository,
                mockk(relaxed = true),
            )

        fun equip(
            bindings: InMemoryCaseResourceBindingService,
            caseId: UUID,
            status: CaseResourceStatus = CaseResourceStatus.READY,
        ) = bindings.create(
            CaseResourceBinding(
                rootCaseId = caseId,
                namespaceId = namespaceId,
                integrationConfigId = UUID.randomUUID(),
                status = status,
            ),
        )

        suspend fun resumeAfterDeferral(statusWhileWaiting: CaseStatus): Agent {
            val agent = finishingAgent()
            val caseRepository = InMemoryCaseRepository()
            val gate = TestLaunchGate()
            val service = buildService(agent = agent, caseRepository = caseRepository, caseLaunchGate = gate)
            val case = service.create(Case(namespaceId = namespaceId))
            service.addMessage(case.id, userActor, listOf(MessageContent.Text("hello")))
            caseRepository.save(case.copy(status = statusWhileWaiting))
            gate.open = true
            service.resumeIfPending(case.id)
            // Give a launch, if one happens, the chance to reach the agent before asserting.
            delay(200)
            service.shutdown()
            return agent
        }

        listOf(CaseStatus.KILLED, CaseStatus.ERROR).forEach { status ->
            listOf(false, true).forEach { withWorkspace ->
                "fresh messages to $status cases preserve the optional workspace policy (equipped=$withWorkspace)" {
                    val repository = InMemoryCaseRepository()
                    val case = repository.save(Case(namespaceId = namespaceId, status = status))
                    val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                    val roots = mockk<CaseWorkspaceResolver>()
                    val binding =
                        if (withWorkspace) {
                            CaseResourceBinding(
                                rootCaseId = case.id,
                                namespaceId = namespaceId,
                                integrationConfigId = UUID.randomUUID(),
                                status = CaseResourceStatus.READY,
                            )
                        } else {
                            null
                        }
                    every { roots.resolve(case.id) } returns binding?.let { CaseWorkspace(it, Path.of("/tmp/case/repo")) }
                    val agent = finishingAgent()
                    val service =
                        buildService(
                            agent = agent,
                            caseRepository = repository,
                            caseEventService = events,
                            caseLaunchGate = GitCaseLaunchGate(roots, repository, mockk(relaxed = true)),
                        )
                    try {
                        if (withWorkspace) {
                            shouldThrow<ConflictException> {
                                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do more work")))
                            }
                            events.findByParent(case.id) shouldBe emptyList()
                            service.findActiveRuntime(case.id) shouldBe null
                            service.activeCoroutineCount shouldBe 0
                            repository.findByIds(listOf(case.id)).single().status shouldBe status
                        } else {
                            service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do more work")))
                            withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                            verify(exactly = 1) { agent.run(any<List<CaseEvent>>(), any()) }
                            events
                                .findByParent(case.id)
                                .filterIsInstance<MessageEvent>()
                                .single { it.actor.role == ActorRole.USER }
                                .content shouldBe listOf(MessageContent.Text("Do more work"))
                        }
                    } finally {
                        service.shutdown()
                    }
                }
            }
        }

        "workspace input is emitted before preparation and survives cancellation in conversation history" {
            val gate = TestLaunchGate()
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(caseLaunchGate = gate, caseEventService = events)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val runtime = service.getCaseRuntime(case.id)
                val receipt = async { runtime.events.filterIsInstance<MessageEvent>().first() }
                awaitSubscribers(runtime)
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do the work")))
                val displayed = withTimeout(2_000) { receipt.await() }
                displayed.content shouldBe listOf(MessageContent.Text("Do the work"))
                events.findByParent(case.id).filterIsInstance<MessageEvent>() shouldBe listOf(displayed)
                service.interruptCase(case.id)
                events.findByParent(case.id).filterIsInstance<MessageEvent>() shouldBe listOf(displayed)
                runtime.isRunning() shouldBe false
            } finally {
                service.shutdown()
            }
        }

        "a new instruction after Stop while preparing executes when the workspace becomes ready" {
            val agent = finishingAgent()
            val gate = TestLaunchGate()
            val service = buildService(agent = agent, caseLaunchGate = gate, idleEvictionGraceMs = 25L)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Cancelled instruction")))
                service.interruptCase(case.id)
                service.getById(case.id).status shouldBe CaseStatus.IDLE
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("New instruction")))
                service.getById(case.id).status shouldBe CaseStatus.PENDING
                delay(100)
                service.findActiveRuntime(case.id)!!.statusFlow.value shouldBe CaseStatus.PENDING
                gate.open = true
                service.resumeIfPending(case.id)
                withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                verify(exactly = 1) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        "message admission does not wait on preparation and resumes after a short lock owner too" {
            val rootId = UUID.randomUUID()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder =
                Thread {
                    WorkspaceLifecycleLocks.withRoot(rootId) {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
            val repository = InMemoryCaseRepository()
            val roots = mockk<CaseWorkspaceResolver>()
            every { roots.resolve(any<UUID>()) } returns
                CaseWorkspace(
                    CaseResourceBinding(
                        rootCaseId = rootId,
                        namespaceId = namespaceId,
                        integrationConfigId = UUID.randomUUID(),
                        status = CaseResourceStatus.READY,
                    ),
                    Path.of("/tmp/case/repo"),
                )
            val gate = GitCaseLaunchGate(roots, repository, mockk(relaxed = true))
            val agent = finishingAgent()
            val service = buildService(agent = agent, caseRepository = repository, caseLaunchGate = gate)
            try {
                holder.start()
                entered.await(5, TimeUnit.SECONDS) shouldBe true
                val case = service.create(Case(namespaceId = namespaceId))
                val started = System.nanoTime()
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Wait for workspace")))
                (TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 1_000) shouldBe true
                release.count shouldBe 1L
                service.getById(case.id).status shouldBe CaseStatus.PENDING
                verify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
                release.countDown()
                withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                verify(exactly = 1) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                release.countDown()
                holder.join(5_000)
                service.shutdown()
            }
        }

        "a new service does not automatically replay persisted pending input but accepts a fresh message" {
            val repository = InMemoryCaseRepository()
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val gate = TestLaunchGate()
            val agent = finishingAgent()
            val before =
                buildService(
                    agent = agent,
                    caseRepository = repository,
                    caseEventService = events,
                    caseLaunchGate = gate,
                )
            val after = buildService(agent = agent, caseRepository = repository, caseEventService = events)
            try {
                val case = before.create(Case(namespaceId = namespaceId))
                before.addMessage(case.id, userActor, listOf(MessageContent.Text("Before restart")))
                // Simulate another process with the same persisted case/events but no live queue.
                // Opening the conversation may rehydrate a runtime; it must not imply admission.
                after.getCaseRuntime(case.id)
                after.resumeIfPending(case.id)
                delay(100)
                verify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
                events
                    .findByParent(case.id)
                    .filterIsInstance<MessageEvent>()
                    .single()
                    .content shouldBe
                    listOf(MessageContent.Text("Before restart"))
                after.addMessage(case.id, userActor, listOf(MessageContent.Text("Continue manually")))
                withTimeout(3_000) {
                    while (after.getById(case.id).status != CaseStatus.IDLE) delay(10)
                }
                verify(exactly = 1) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                before.shutdown()
                after.shutdown()
            }
        }

        "shutdown retains the historical non-Git status and fresh-message behavior" {
            val repository = InMemoryCaseRepository()
            val bindings = InMemoryCaseResourceBindingService()
            val before = buildService(caseRepository = repository, caseLaunchGate = gitGate(repository, bindings))
            val case = before.create(Case(namespaceId = namespaceId))
            before.shutdown()
            before.getById(case.id).status shouldBe CaseStatus.KILLED
            val agent = finishingAgent()
            val after =
                buildService(agent = agent, caseRepository = repository, caseLaunchGate = gitGate(repository, bindings))
            try {
                after.addMessage(case.id, userActor, listOf(MessageContent.Text("Fresh non-Git instruction")))
                withTimeout(3_000) { while (after.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                verify(exactly = 1) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                after.shutdown()
            }
        }

        "a user Kill during shutdown remains terminal" {
            val repository = InMemoryCaseRepository()
            val bindings = InMemoryCaseResourceBindingService()
            val realGate = gitGate(repository, bindings)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val gate =
                object : CaseLaunchGate by realGate {
                    override fun keepOpenOnShutdown(caseId: UUID): Boolean {
                        val keepOpen = realGate.keepOpenOnShutdown(caseId)
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        return keepOpen
                    }
                }
            val service = buildService(caseRepository = repository, caseLaunchGate = gate)
            val case = service.create(Case(namespaceId = namespaceId))
            equip(bindings, case.id)
            val stopping = async(Dispatchers.IO) { service.shutdown() }
            try {
                entered.await(5, TimeUnit.SECONDS) shouldBe true
                service.killCase(case.id)
                release.countDown()
                withTimeout(3_000) { stopping.await() }
                service.getById(case.id).status shouldBe CaseStatus.KILLED
                service.findActiveRuntime(case.id) shouldBe null
            } finally {
                release.countDown()
                stopping.await()
            }
        }

        "a Kill arriving while a launch is being admitted is not lost" {
            val admitting = CountDownLatch(1)
            val releaseAdmission = CountDownLatch(1)
            val gate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision {
                        admitting.countDown()
                        check(releaseAdmission.await(5, TimeUnit.SECONDS))
                        return LaunchDecision.Admit
                    }
                }
            val agent = finishingAgent()
            val service = buildService(agent = agent, caseLaunchGate = gate)
            val case = service.create(Case(namespaceId = namespaceId))
            try {
                val sending =
                    thread {
                        service.addMessage(
                            case.id,
                            userActor,
                            listOf(MessageContent.Text("Admitted instruction")),
                        )
                    }
                admitting.await(5, TimeUnit.SECONDS) shouldBe true
                // The decision runs outside the admission lock: the Kill takes the turn back without waiting for it.
                val killing = thread { service.killCase(case.id) }
                killing.join(5_000)
                killing.isAlive shouldBe false
                releaseAdmission.countDown()
                sending.join(5_000)
                withTimeout(3_000) { while (service.hasRunningExecutions(listOf(case.id))) delay(10) }
                service.getById(case.id).status shouldBe CaseStatus.KILLED
                verify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                releaseAdmission.countDown()
                service.shutdown()
            }
        }

        "Kill cancels an admitted Git launch before it can reset the runtime flags" {
            val repository = InMemoryCaseRepository()
            val bindings = InMemoryCaseResourceBindingService()
            val agent = finishingAgent()
            val service =
                buildService(agent = agent, caseRepository = repository, caseLaunchGate = gitGate(repository, bindings))
            val case = service.create(Case(namespaceId = namespaceId))
            equip(bindings, case.id)
            val runtime = service.getCaseRuntime(case.id)
            try {
                // Holding the admission lock keeps the admitted job from entering run() and resetting the flags.
                synchronized(runtime) {
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("Admitted instruction")))
                    service.hasRunningExecutions(listOf(case.id)) shouldBe true
                    runtime.isRunning() shouldBe false
                    service.killCase(case.id)
                }
                withTimeout(3_000) { while (service.hasRunningExecutions(listOf(case.id))) delay(10) }
                service.getById(case.id).status shouldBe CaseStatus.KILLED
                service.findActiveRuntime(case.id) shouldBe null
                verify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        // Only a genuinely pending turn is resumed: a kill sets its flags on the runtime live at the
        // time and run() clears them on entry, so the status read from the store is the guard.
        listOf(CaseStatus.KILLED to 0, CaseStatus.IDLE to 0, CaseStatus.PENDING to 1).forEach { (status, runs) ->
            "resumeIfPending runs a turn deferred while the case became $status $runs time(s)" {
                val agent = resumeAfterDeferral(status)

                coVerify(exactly = runs) { agent.run(any<List<CaseEvent>>(), any()) }
            }
        }

        listOf("coordination", "launch check").forEach { failing ->
            "a failing $failing warns the user once, returns the case to IDLE and never runs the message" {
                val gate =
                    object : CaseLaunchGate {
                        override fun launchDecision(caseId: UUID): LaunchDecision =
                            if (failing == "launch check") throw IllegalStateException("Neo4j unavailable") else LaunchDecision.Admit

                        override fun withAdmission(
                            caseId: UUID,
                            onAvailable: () -> Unit,
                            action: () -> Unit,
                        ) {
                            if (failing == "coordination") throw IllegalStateException("Neo4j session expired")
                            action()
                        }
                    }
                val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val agent = finishingAgent()
                val service = buildService(agent = agent, caseLaunchGate = gate, caseEventService = events)
                try {
                    val case = service.create(Case(namespaceId = namespaceId))

                    // The message is stored: a gate error must not become an HTTP failure.
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do the work")))

                    withTimeout(3_000) { while (events.findByParent(case.id).none { it is WarnEvent }) delay(10) }
                    withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                    events.findByParent(case.id).filterIsInstance<WarnEvent>().size shouldBe 1
                    service.hasRunningExecutions(listOf(case.id)) shouldBe false
                    service.resumeIfPending(case.id)
                    delay(100)
                    coVerify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
                } finally {
                    service.shutdown()
                }
            }
        }

        "completed execution jobs are released after idle eviction and a later message still runs" {
            val agent = finishingAgent()
            val gate = TestLaunchGate().also { it.open = true } // Admit immediately
            val service = buildService(agent = agent, idleEvictionGraceMs = 25L, caseLaunchGate = gate)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                repeat(2) { index ->
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("message $index")))
                    withTimeout(3_000) {
                        while (service.findActiveRuntime(case.id) != null) delay(10)
                    }
                    service.hasRunningExecutions(listOf(case.id)) shouldBe false
                    service.trackedExecutionCount shouldBe 0
                }
                verify(exactly = 2) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        "an admitted launch counts as running before its runtime starts" {
            val agent = finishingAgent()
            val gate = TestLaunchGate().also { it.open = true }
            val service = buildService(agent = agent, caseLaunchGate = gate)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val runtime = service.getCaseRuntime(case.id)
                // Holding the admission lock keeps the admitted job from entering run().
                synchronized(runtime) {
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("admitted instruction")))
                    // The launch is owned, so a cleanup checking running executions waits for it.
                    runtime.isRunning() shouldBe false
                    service.hasRunningExecutions(listOf(case.id)) shouldBe true
                    service.trackedExecutionCount shouldBe 1
                }
                withTimeout(3_000) {
                    while (service.getById(case.id).status != CaseStatus.IDLE || service.trackedExecutionCount != 0) {
                        delay(
                            10,
                        )
                    }
                }
                service.hasRunningExecutions(listOf(case.id)) shouldBe false
                verify(exactly = 1) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        "a resume landing while the gate decides to wait still starts the turn once" {
            lateinit var service: CaseServiceImpl
            val ready = AtomicBoolean()
            val gate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision {
                        if (ready.get()) return LaunchDecision.Admit
                        // The workspace becomes ready and its preparation resumes held turns before this Wait returns.
                        ready.set(true)
                        val resuming = thread { service.resumeIfPending(caseId) }
                        resuming.join(5_000)
                        check(!resuming.isAlive) { "the resume waited for this decision" }
                        return LaunchDecision.Wait("workspace still preparing when read")
                    }
                }
            val agent = finishingAgent()
            service = buildService(agent = agent, caseLaunchGate = gate)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Wait for workspace")))
                withTimeout(3_000) {
                    while (service.getById(case.id).status != CaseStatus.IDLE || service.trackedExecutionCount != 0) {
                        delay(
                            10,
                        )
                    }
                }
                verify(exactly = 1) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        listOf("refusal", "gate failure").forEach { outcome ->
            "a $outcome is decided and reported outside the admission lock" {
                lateinit var runtime: CaseRuntime
                val decidedUnderLock = AtomicBoolean()
                val warnedUnderLock = AtomicBoolean()
                val gate =
                    object : CaseLaunchGate {
                        override fun launchDecision(caseId: UUID): LaunchDecision {
                            decidedUnderLock.set(Thread.holdsLock(runtime))
                            if (outcome == "gate failure") throw IllegalStateException("Neo4j unavailable")
                            return LaunchDecision.Refuse("workspace preparation failed")
                        }
                    }
                val store = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val events =
                    object : CaseEventService by store {
                        override fun create(entity: CaseEvent): CaseEvent {
                            if (entity is WarnEvent) warnedUnderLock.set(Thread.holdsLock(runtime))
                            return store.create(entity)
                        }
                    }
                val service = buildService(caseLaunchGate = gate, caseEventService = events)
                try {
                    val case = service.create(Case(namespaceId = namespaceId))
                    runtime = service.getCaseRuntime(case.id)
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do the work")))
                    withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                    store.findByParent(case.id).filterIsInstance<WarnEvent>().size shouldBe 1
                    decidedUnderLock.get() shouldBe false
                    warnedUnderLock.get() shouldBe false
                } finally {
                    service.shutdown()
                }
            }
        }

        "a refusal whose warning cannot be stored does not fail the message and still returns the case to IDLE" {
            val store = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val events =
                object : CaseEventService by store {
                    override fun create(entity: CaseEvent): CaseEvent =
                        if (entity is WarnEvent) {
                            throw IllegalStateException("Neo4j unavailable")
                        } else {
                            store.create(
                                entity,
                            )
                        }
                }
            val gate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision = LaunchDecision.Refuse("workspace preparation failed")
                }
            val agent = finishingAgent()
            val service = buildService(agent = agent, caseLaunchGate = gate, caseEventService = events)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do the work")))
                service.getById(case.id).status shouldBe CaseStatus.IDLE
                verify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        "a Kill landing while a refusal is being reported keeps the case KILLED" {
            lateinit var service: CaseServiceImpl
            val store = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val events =
                object : CaseEventService by store {
                    override fun create(entity: CaseEvent): CaseEvent {
                        val saved = store.create(entity)
                        if (entity is WarnEvent) {
                            val killing = thread { service.killCase(entity.caseId) }
                            killing.join(5_000)
                            check(!killing.isAlive) { "the Kill waited for the refusal report" }
                        }
                        return saved
                    }
                }
            val gate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision = LaunchDecision.Refuse("workspace preparation failed")
                }
            val agent = finishingAgent()
            service = buildService(agent = agent, caseLaunchGate = gate, caseEventService = events)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do the work")))
                service.getById(case.id).status shouldBe CaseStatus.KILLED
                verify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        "shutdown stops a running equipped turn without closing the case" {
            val repository = InMemoryCaseRepository()
            val bindings = InMemoryCaseResourceBindingService()
            var caseId: UUID? = null
            val started = CountDownLatch(1)
            val agent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val shouldContinue = secondArg<() -> Boolean>()
                        flow {
                            started.countDown()
                            // A step that never suspends notices the stop only through shouldContinue.
                            while (shouldContinue() && currentCoroutineContext().isActive) Thread.sleep(5)
                            // End only once shutdown released the case, so the run reaches no cancellation check first.
                            while (repository
                                    .findByIds(listOfNotNull(caseId))
                                    .single()
                                    .status != CaseStatus.IDLE
                            ) {
                                Thread.sleep(5)
                            }
                        }
                    }
                }
            val service =
                buildService(agent = agent, caseRepository = repository, caseLaunchGate = gitGate(repository, bindings))
            val case = service.create(Case(namespaceId = namespaceId))
            caseId = case.id
            equip(bindings, case.id)
            val runtime = service.getCaseRuntime(case.id)
            service.addMessage(case.id, userActor, listOf(MessageContent.Text("Long instruction")))
            started.await(5, TimeUnit.SECONDS) shouldBe true
            service.shutdown()
            withTimeout(5_000) { while (runtime.isRunning()) delay(10) }
            repository.findByIds(listOf(case.id)).single().status shouldBe CaseStatus.IDLE
        }

        "shutdown releases a kept-open case outside the admission lock" {
            val inner = InMemoryCaseRepository()
            var runtime: CaseRuntime? = null
            val ioUnderLock = AtomicBoolean()
            val repository =
                object : CaseRepository by inner {
                    override fun findByIds(
                        ids: Collection<UUID>,
                        withRemoved: Boolean,
                    ): List<Case> {
                        if (runtime?.let { Thread.holdsLock(it) } == true) ioUnderLock.set(true)
                        return inner.findByIds(ids, withRemoved)
                    }

                    override fun save(entity: Case): Case {
                        if (runtime?.let { Thread.holdsLock(it) } == true) ioUnderLock.set(true)
                        return inner.save(entity)
                    }
                }
            val bindings = InMemoryCaseResourceBindingService()
            val service = buildService(caseRepository = repository, caseLaunchGate = gitGate(repository, bindings))
            val case = service.create(Case(namespaceId = namespaceId))
            equip(bindings, case.id)
            runtime = service.getCaseRuntime(case.id)
            service.shutdown()
            inner.findByIds(listOf(case.id)).single().status shouldBe CaseStatus.IDLE
            ioUnderLock.get() shouldBe false
        }

        "a Kill landing while shutdown releases a kept-open case keeps it KILLED" {
            val inner = InMemoryCaseRepository()
            lateinit var service: CaseServiceImpl
            val pauseRelease = AtomicBoolean()
            val repository =
                object : CaseRepository by inner {
                    override fun save(entity: Case): Case {
                        if (entity.status == CaseStatus.IDLE && pauseRelease.compareAndSet(true, false)) {
                            val killing = thread { service.killCase(entity.id) }
                            killing.join(5_000)
                            check(!killing.isAlive) { "the Kill waited for the shutdown release" }
                        }
                        return inner.save(entity)
                    }
                }
            val bindings = InMemoryCaseResourceBindingService()
            service = buildService(caseRepository = repository, caseLaunchGate = gitGate(repository, bindings))
            val case = service.create(Case(namespaceId = namespaceId))
            equip(bindings, case.id)
            pauseRelease.set(true)
            service.shutdown()
            inner.findByIds(listOf(case.id)).single().status shouldBe CaseStatus.KILLED
        }

        "a Stop halts cost tracking before it releases a held sub-case turn" {
            val order = java.util.Collections.synchronizedList(mutableListOf<String>())
            val inner = InMemoryCaseRepository()
            var childId: UUID? = null
            val repository =
                object : CaseRepository by inner {
                    override fun save(entity: Case): Case {
                        if (entity.id == childId && entity.status == CaseStatus.IDLE) order += "child released"
                        return inner.save(entity)
                    }
                }
            val runCost = mockk<RunCostService>(relaxed = true)
            every { runCost.stop(any()) } answers { order += "cost stopped" }
            val service =
                buildService(
                    caseRepository = repository,
                    caseLaunchGate = TestLaunchGate(),
                    usageConfig = UsageConfigProperties(enabled = true),
                    runCostService = runCost,
                )
            try {
                val parent = service.create(Case(namespaceId = namespaceId))
                val child = service.create(Case(namespaceId = namespaceId, parentCaseId = parent.id))
                childId = child.id
                service.addMessage(child.id, userActor, listOf(MessageContent.Text("held instruction")))
                service.getById(child.id).status shouldBe CaseStatus.PENDING
                service.interruptCase(parent.id)
                order shouldBe listOf("cost stopped", "child released")
            } finally {
                service.shutdown()
            }
        }

        "shutdown during the admission check starts nothing and tracks nothing" {
            lateinit var service: CaseServiceImpl
            val gate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision {
                        service.shutdown()
                        return LaunchDecision.Admit
                    }
                }
            val agent = finishingAgent()
            service = buildService(agent = agent, caseLaunchGate = gate)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                // The shutdown lands during the decision: it takes the turn back and cancels the scope,
                // so the admitted decision finds nothing to start and nothing stays tracked.
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("pending instruction")))
                service.trackedExecutionCount shouldBe 0
                service.hasRunningExecutions(listOf(case.id)) shouldBe false
                verify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // LaunchDecision.Refuse: FAILED workspace emits WarnEvent and returns to IDLE
        // -------------------------------------------------------------------------

        "a FAILED workspace is permanently refused: WarnEvent emitted and case returns to IDLE" {
            // Before LaunchDecision, canLaunch returned false for both FAILED and PREPARING.
            // A FAILED binding would keep the case PENDING indefinitely with no warning.
            // After the fix, Refuse triggers failAdmission-like behaviour: WarnEvent + IDLE.
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val agent = finishingAgent()
            val gate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision =
                        LaunchDecision.Refuse("workspace preparation failed: disk quota exceeded")
                }
            val service = buildService(agent = agent, caseLaunchGate = gate, caseEventService = events)
            try {
                val case = service.create(Case(namespaceId = namespaceId))

                // The message is stored: a gate Refuse must not become an HTTP failure.
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Do the work")))

                withTimeout(3_000) { while (events.findByParent(case.id).none { it is WarnEvent }) delay(10) }
                withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                events.findByParent(case.id).filterIsInstance<WarnEvent>().size shouldBe 1
                service.hasRunningExecutions(listOf(case.id)) shouldBe false
                // A second resumeIfPending must not re-run the message: deferredRuns was cleared.
                service.resumeIfPending(case.id)
                delay(100)
                coVerify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        "a turn held while its workspace prepares is refused once the preparation fails and the worker hands it back" {
            val repository = InMemoryCaseRepository()
            val bindings = InMemoryCaseResourceBindingService()
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val agent = finishingAgent()
            val service =
                buildService(
                    agent = agent,
                    caseRepository = repository,
                    caseEventService = events,
                    caseLaunchGate = gitGate(repository, bindings),
                )
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val binding = equip(bindings, case.id, CaseResourceStatus.REQUESTED)
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("Analyse the billing module")))
                withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.PENDING) delay(10) }
                bindings.update(binding.copy(status = CaseResourceStatus.FAILED, failureReason = "clone refused"))

                // What the workspace worker does once a preparation has settled.
                service.resumeIfPending(case.id)

                withTimeout(3_000) { while (events.findByParent(case.id).none { it is WarnEvent }) delay(10) }
                withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                delay(100)
                coVerify(exactly = 0) { agent.run(any<List<CaseEvent>>(), any()) }
            } finally {
                service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // Concurrent message during a running turn with gate installed
        // -------------------------------------------------------------------------

        "a second message sent while a gated turn is running is silently dropped (policy: no queue during run)" {
            // ## Policy: no turn queue while a turn is running
            //
            // Sequence (gate permissive, always Admit):
            //
            // 1. Turn 1 starts: runInFlight = true, status RUNNING.
            // 2. Message 2 arrives → launch() → claimPending() returns null because
            //    isRunning() is true; deferredRuns += id but status stays RUNNING.
            // 3. admitRun sees J1 still running, re-adds id to deferredRuns and registers
            //    J1.invokeOnCompletion { resumeIfPending }.
            // 4. J1 completes, status persisted to IDLE.
            // 5. resumeIfPending: id is in deferredRuns but statusOf(id) != PENDING →
            //    deferredRuns.remove(id); return. Turn 2 is silently dropped.
            //
            // This is the deliberate policy: the gate's deferredRuns set tracks process-local
            // intent, not a persistent queue. A turn that cannot claim PENDING because
            // another turn is already running is lost. The invariant is pinned here so a
            // future refactor of resumeIfPending cannot change it unnoticed.

            val runStarted = CountDownLatch(1)
            val releaseRun = CountDownLatch(1)

            val blockingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            runStarted.countDown()
                            check(releaseRun.await(5, TimeUnit.SECONDS))
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }

            // Gate always admits: the test is about what happens when message 2 arrives
            // while turn 1 is already running (not about gate deferral).
            val gate = TestLaunchGate().also { it.open = true }
            val service = buildService(agent = blockingAgent, caseLaunchGate = gate)
            try {
                val case = service.create(Case(namespaceId = namespaceId))

                // Send message 1 and wait until the agent is actually running.
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("message 1")))
                runStarted.await(5, TimeUnit.SECONDS) shouldBe true
                service.findActiveRuntime(case.id)!!.isRunning() shouldBe true

                // Send message 2 while turn 1 is blocking. claimPending() returns null
                // (isRunning() is true), so deferredRuns gets the id but status stays RUNNING.
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("message 2")))

                // Release turn 1.
                releaseRun.countDown()

                // Wait for the case to settle to IDLE.
                withTimeout(3_000) { while (service.getById(case.id).status != CaseStatus.IDLE) delay(10) }
                withTimeout(3_000) { while (service.hasRunningExecutions(listOf(case.id))) delay(10) }

                // Policy: turn 2 is dropped. The agent ran exactly once (for message 1).
                // deferredRuns is empty — resumeIfPending cleaned it up.
                verify(exactly = 1) { blockingAgent.run(any<List<CaseEvent>>(), any()) }
                service.trackedExecutionCount shouldBe 0
            } finally {
                releaseRun.countDown()
                service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // Regression: AgentFinishedEvent must be pushed into the runtime event list
        // -------------------------------------------------------------------------

        "agent runs exactly once and case reaches IDLE after a single message" {
            // This is the direct regression test for the infinite-loop bug.
            //
            // Before the fix, CaseServiceImpl.runAgent collected agent events and persisted
            // them but never called runtime.pushEvents(). processNextStep therefore never
            // saw AgentFinishedEvent and kept re-running the agent indefinitely.
            //
            // After the fix, agent events whose caseId matches the current case are pushed
            // into the runtime's event list, allowing processNextStep to detect
            // AgentFinishedEvent and set stopRequested = true.

            var runCallCount = 0
            val countingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        runCallCount++
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }

            val service = buildService(countingAgent)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            runCallCount shouldBe 1
            service.getById(case.id).status shouldBe CaseStatus.IDLE
            // isAgentAuthorized must have been called once with the agent name to authorize the redirect
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    agentName,
                )
            }
        }

        // -------------------------------------------------------------------------
        // User validation: case must not run without a valid active user
        // -------------------------------------------------------------------------

        "case transitions to ERROR when userId is null (actor id is not a valid UUID)" {
            val actorWithNonUuidId = Actor(id = "not-a-uuid", displayName = "Unknown", role = ActorRole.USER)
            val service = buildService()
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.ERROR, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = actorWithNonUuidId,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.ERROR
            // userId is not a valid UUID so isAgentAuthorized is never reached (userId is null)
            verify(exactly = 0) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    any(),
                    any(),
                    any(),
                )
            }
        }

        "case transitions to ERROR when userId does not resolve to a known user" {
            val unknownUserId = UUID.randomUUID()
            val actorWithUnknownUser =
                Actor(id = unknownUserId.toString(), displayName = "Ghost", role = ActorRole.USER)
            val userService = mockk<UserService> { every { findById(any()) } returns null }
            val service = buildService(userService = userService)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.ERROR, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = actorWithUnknownUser,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.ERROR
            // isAgentAuthorized is called before runAgent fails on user lookup
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    any(),
                    any(),
                    agentName,
                )
            }
        }

        // -------------------------------------------------------------------------
        // Event sequence persisted to the event store
        // -------------------------------------------------------------------------

        "persisted events contain the full agent lifecycle sequence" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns finishingAgent()
                }
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = caseEventService,
                    userService = userService,
                    namespaceService = namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hi")),
            )
            awaiter.join()

            val events = caseEventService.findByParent(case.id)
            events shouldHaveAtLeastSize 4

            val agentEvents =
                events.filter {
                    it is MessageEvent ||
                        it is AgentSelectedEvent ||
                        it is AgentRunningEvent ||
                        it is AgentFinishedEvent
                }

            agentEvents shouldHaveAtLeastSize 4
            agentEvents[0].shouldBeInstanceOf<MessageEvent>()
            agentEvents[1].shouldBeInstanceOf<AgentSelectedEvent>()
            agentEvents[2].shouldBeInstanceOf<AgentRunningEvent>()
            agentEvents[3].shouldBeInstanceOf<AgentFinishedEvent>()
            // isAgentAuthorized called once for the AgentSelectedEvent -> AgentRunningEvent transition
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    agentName,
                )
            }
        }

        // -------------------------------------------------------------------------
        // handleStatusChange emits CaseStatusEvent on the runtime's SSE Flow
        // -------------------------------------------------------------------------
        //
        // These tests are the direct guard for the emit in handleStatusChange:
        //
        //   activeRuntimes[caseId]?.let {
        //       it.emitEvent(savedStatusEvent)   ← this line must exist
        //       ...
        //   }
        //
        // Removing that call leaves the persistence tests (status == IDLE) green but
        // breaks these Flow-subscription tests, because no CaseStatusEvent ever
        // appears in runtime.events.

        "handleStatusChange emits RUNNING then IDLE CaseStatusEvents on the runtime Flow" {
            // Subscribe to the runtime's events Flow BEFORE triggering any status change.
            // We collect CaseStatusEvents until we have seen IDLE, then stop.
            //
            // This test fails if the emitEvent(savedStatusEvent) call is removed from
            // handleStatusChange, because no CaseStatusEvent would ever arrive on the Flow
            // (the persistence-based assertion `status == IDLE` would still pass).

            val service = buildService()
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)

            val collectedStatuses = mutableListOf<CaseStatus>()
            val collectorScope = CoroutineScope(Dispatchers.IO)
            val collectJob: Job =
                collectorScope.launch {
                    withTimeout(8_000) {
                        runtime.events
                            .filterIsInstance<CaseStatusEvent>()
                            // takeWhile completes the flow cleanly once IDLE is seen.
                            .takeWhile { event ->
                                collectedStatuses.add(event.status)
                                event.status != CaseStatus.IDLE
                            }.toList()
                        // Add IDLE itself: takeWhile consumed it without adding.
                        collectedStatuses.add(CaseStatus.IDLE)
                    }
                }

            // Wait until the collector coroutine is actually subscribed to the SharedFlow
            // before sending the message. subscriptionCount is updated synchronously on
            // subscribe, so this is race-free unlike an arbitrary delay.
            awaitSubscribers(runtime)

            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )

            collectJob.join()

            collectedStatuses.contains(CaseStatus.RUNNING) shouldBe true
            collectedStatuses.contains(CaseStatus.IDLE) shouldBe true
            // RUNNING must precede IDLE
            collectedStatuses.indexOf(CaseStatus.RUNNING) shouldBe 0
        }

        "handleStatusChange emits KILLED CaseStatusEvent on the runtime Flow before eviction" {
            // killCase() calls handleStatusChange(KILLED).
            // The implementation must emit the status event BEFORE removing the runtime
            // from activeRuntimes, so that SSE clients receive the final status.
            //
            // This test fails if emitEvent(savedStatusEvent) is removed from
            // handleStatusChange, because the KILLED event would never arrive on the Flow.

            val service = buildService()
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)

            val killedEventReceived =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val collectorScope = CoroutineScope(Dispatchers.IO)
            val collectJob: Job =
                collectorScope.launch {
                    withTimeout(5_000) {
                        runtime.events
                            .filterIsInstance<CaseStatusEvent>()
                            .takeWhile { event -> event.status != CaseStatus.KILLED }
                            .toList()
                        // takeWhile completed — the KILLED event was seen.
                        killedEventReceived.set(true)
                    }
                }

            awaitSubscribers(runtime)

            service.killCase(case.id)

            collectJob.join()

            killedEventReceived.get() shouldBe true
        }

        "handleStatusChange emits ERROR CaseStatusEvent on the runtime Flow" {
            // Force the case into ERROR status via update() — this routes through
            // handleStatusChange, which must call emitEvent(savedStatusEvent).
            //
            // This test fails if emitEvent(savedStatusEvent) is removed from
            // handleStatusChange, because the ERROR event would never arrive on the Flow.

            val service = buildService()
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)

            val errorEventReceived =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val collectorScope = CoroutineScope(Dispatchers.IO)
            val collectJob: Job =
                collectorScope.launch {
                    withTimeout(5_000) {
                        runtime.events
                            .filterIsInstance<CaseStatusEvent>()
                            .takeWhile { event -> event.status != CaseStatus.ERROR }
                            .toList()
                        // takeWhile completed — the ERROR event was seen.
                        errorEventReceived.set(true)
                    }
                }

            awaitSubscribers(runtime)

            // Route the ERROR status change through handleStatusChange.
            service.update(case.copy(status = CaseStatus.ERROR))

            collectJob.join()

            errorEventReceived.get() shouldBe true
        }

        // -------------------------------------------------------------------------
        // TextChunkEvent must not be persisted
        // -------------------------------------------------------------------------

        "TransientCaseEvents are not persisted but do appear on the SSE flow" {
            // TransientCaseEvents (TextChunkEvent, ThinkingEvent, ...) must reach the
            // SSE flow for real-time display but must NOT be written to the event store
            // and must NOT be pushed into the runtime's in-memory event list.

            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val chunkingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(ThinkingEvent(namespaceId = namespaceId, caseId = caseId))
                            emit(TextChunkEvent(namespaceId = namespaceId, caseId = caseId, chunk = "Hello"))
                            emit(TextChunkEvent(namespaceId = namespaceId, caseId = caseId, chunk = " world"))
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }

            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(agentName, namespaceId, any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns chunkingAgent
                }
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)

            // Subscribe to both the IDLE gate and text chunks BEFORE sending the message
            // so no events are missed on the hot SharedFlow (replay = 0).
            //
            // Both collectors run until the case reaches IDLE: the chunk collector stops
            // on the AgentFinishedEvent (which immediately precedes IDLE), the idle
            // collector stops on the CaseStatusEvent(IDLE). This avoids the race where
            // chunkCollectJob.cancel() fires before the dispatcher has delivered all
            // TextChunkEvents to the collector coroutine.
            val collectedChunks = mutableListOf<TextChunkEvent>()
            val collectorScope = CoroutineScope(Dispatchers.IO)
            val idleJob: Job =
                collectorScope.launch {
                    withTimeout(8_000) {
                        runtime.events
                            .filterIsInstance<CaseStatusEvent>()
                            .takeWhile { it.status != CaseStatus.IDLE }
                            .toList()
                    }
                }
            // Collect TextChunkEvents until AgentFinishedEvent signals the end of the
            // agent turn. This bounds the collector without relying on external cancel().
            val chunkCollectJob: Job =
                collectorScope.launch {
                    withTimeout(8_000) {
                        runtime.events
                            .takeWhile { it !is AgentFinishedEvent }
                            .filterIsInstance<TextChunkEvent>()
                            .toList()
                            .also { collectedChunks.addAll(it) }
                    }
                }

            // Wait until both collectors (idleJob + chunkCollectJob) are subscribed.
            awaitSubscribers(runtime, count = 2)

            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hi")),
            )

            idleJob.join()
            chunkCollectJob.join() // both collectors are self-terminating — no cancel() needed

            service.getById(case.id).status shouldBe CaseStatus.IDLE

            val persisted = caseEventService.findByParent(case.id)
            // Orchestration events must still be persisted
            persisted.filterIsInstance<AgentFinishedEvent>() shouldHaveAtLeastSize 1

            // TransientCaseEvents must NOT be in the persistent store
            persisted.filterIsInstance<ThinkingEvent>() shouldBe emptyList()
            persisted.filterIsInstance<TextChunkEvent>() shouldBe emptyList()

            // TextChunkEvents MUST have arrived on the SSE flow
            collectedChunks.size shouldBe 2
            collectedChunks[0].chunk shouldBe "Hello"
            collectedChunks[1].chunk shouldBe " world"
        }

        // -------------------------------------------------------------------------
        // Sticky-agent behaviour: second message without @mention reuses last agent
        // -------------------------------------------------------------------------

        // -------------------------------------------------------------------------
        // Default agent routing — environment-level fallback
        // -------------------------------------------------------------------------

        "first message without @mention routes to environment default agent when namespace has none" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = null, // no namespace-level default
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(agentName, namespaceId, any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns finishingAgent()
                }
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(agentName = agentName), // environment-level default
                    InMemoryCaseRepository(),
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            val persistedEvents = caseEventService.findByParent(case.id)
            persistedEvents.filterIsInstance<AgentSelectedEvent>().last().agentName shouldBe agentName
            persistedEvents.filterIsInstance<WarnEvent>() shouldBe emptyList()
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    agentName,
                )
            }
        }

        "namespace default agent takes precedence over environment default agent" {
            val namespaceDefaultName = "namespace-agent"
            val environmentDefaultName = "env-agent"
            val namespaceAgentId = UUID.nameUUIDFromBytes(namespaceDefaultName.toByteArray())
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = namespaceDefaultName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val namespaceAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = namespaceAgentId)
                    every { name } returns namespaceDefaultName
                    every { id } returns namespaceAgentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = namespaceAgentId,
                                    agentName = namespaceDefaultName,
                                ),
                            )
                        }
                    }
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(namespaceDefaultName, namespaceId, any()) } returns namespaceDefaultName
                    coEvery { findAgentByName(namespaceDefaultName, any(), any()) } returns namespaceAgent
                }
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(agentName = environmentDefaultName),
                    InMemoryCaseRepository(),
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            val persistedEvents = caseEventService.findByParent(case.id)
            // namespace agent was selected, not the environment default
            persistedEvents.filterIsInstance<AgentSelectedEvent>().last().agentName shouldBe namespaceDefaultName
            verify(
                exactly = 1,
            ) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    namespaceDefaultName,
                )
            }
        }

        "no default agent at any level produces WarnEvent and stops" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = null,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService = mockk<AgentService>(relaxed = true)
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(agentName = null), // no environment default either
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = caseEventService,
                    userService = userService,
                    namespaceService = namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            val persistedEvents = caseEventService.findByParent(case.id)
            persistedEvents.filterIsInstance<WarnEvent>() shouldHaveAtLeastSize 1
            persistedEvents.filterIsInstance<AgentSelectedEvent>() shouldBe emptyList()
            // no AgentSelectedEvent means isAgentAuthorized is never reached
            verify(exactly = 0) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    any(),
                    any(),
                    any(),
                )
            }
        }

        // -------------------------------------------------------------------------
        // Default agent routing — basic
        // -------------------------------------------------------------------------

        "first message without @mention routes to namespace default agent" {
            val service = buildService()
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    agentName,
                )
            }
        }

        "first message without @mention produces WarnEvent and stops when namespace has no default agent" {
            // Wire the service manually to keep a reference to the event store.
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = null,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            // resolveAgentName is never reached because selectDefaultAgent short-circuits on null
            val agentService = mockk<AgentService>(relaxed = true)
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            // Case must be IDLE (not ERROR): no default is a configuration issue, not a crash
            service.getById(case.id).status shouldBe CaseStatus.IDLE
            // A WarnEvent must have been persisted — it is the only event besides the MessageEvent
            val persistedEvents = caseEventService.findByParent(case.id)
            persistedEvents.filterIsInstance<WarnEvent>() shouldHaveAtLeastSize 1
            // No AgentSelectedEvent: routing stopped at the WarnEvent
            persistedEvents.filterIsInstance<AgentSelectedEvent>() shouldBe emptyList()
            // no AgentSelectedEvent means isAgentAuthorized is never reached
            verify(exactly = 0) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    any(),
                    any(),
                    any(),
                )
            }
        }

        "last active agent unavailable falls back to namespace default" {
            val unavailableAgentName = "old-agent"
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            // resolveAgentName call sequence:
            //   turn 1, @mention path: resolveAgentName(unavailableAgentName) -> unavailableAgentName (found)
            //   turn 2, sticky-agent availability check: resolveAgentName(unavailableAgentName) -> null (gone)
            //   turn 2, default resolution: resolveAgentName(agentName) -> agentName (found)
            val resolveCallCount =
                java.util.concurrent.atomic
                    .AtomicInteger(0)
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(unavailableAgentName, namespaceId, any()) } answers {
                        when (resolveCallCount.incrementAndGet()) {
                            1 -> unavailableAgentName

                            // turn 1: @mention resolves
                            else -> null // turn 2: sticky-agent check fails
                        }
                    }
                    every { resolveAgentName(agentName, namespaceId, any()) } returns agentName
                    coEvery { findAgentByName(any(), any(), any()) } returns finishingAgent()
                }
            val userServiceMock = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    caseEventService,
                    userServiceMock,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            // First turn: explicit @mention of the old agent — resolves and runs normally
            val firstIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("@$unavailableAgentName hello")),
            )
            firstIdle.join()
            awaitNotRunning(runtime)

            // Second turn: no @mention, old agent is gone -> WarnEvent + fallback to default
            val secondIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("follow-up")),
            )
            secondIdle.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            // WarnEvent must have been persisted during the second turn
            val persistedEvents = caseEventService.findByParent(case.id)
            persistedEvents.filterIsInstance<WarnEvent>() shouldHaveAtLeastSize 1
            // Default agent was ultimately selected after the warn
            persistedEvents.filterIsInstance<AgentSelectedEvent>().last().agentName shouldBe agentName
            // turn 1: authorized for unavailableAgentName, turn 2: authorized for agentName (fallback)
            verify(
                exactly = 1,
            ) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    unavailableAgentName,
                )
            }
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    agentName,
                )
            }
        }

        "second message without @mention uses the same agent as the first" {
            // Regression test for the sticky-agent feature.
            //
            // When a user sends `@some-agent hello` and then `follow-up question`,
            // the second message must be handled by `some-agent`, not the default agent.
            //
            // Before the fix, selectAgent() ignored the event history and always fell
            // back to getDefaultAgentName(), so the second message was always routed
            // to the default agent regardless of any prior @mention.

            val defaultAgentName = "default-agent"
            val selectedAgentName = "selected-agent"
            val selectedAgentId = UUID.nameUUIDFromBytes(selectedAgentName.toByteArray())
            val agentCallNames = mutableListOf<String>()

            val selectedAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = selectedAgentId)
                    every { name } returns selectedAgentName
                    every { id } returns selectedAgentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        agentCallNames.add(selectedAgentName)
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = selectedAgentId,
                                    agentName = selectedAgentName,
                                ),
                            )
                        }
                    }
                }

            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = defaultAgentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    // @selected-agent resolves to selectedAgentName
                    every { resolveAgentName(selectedAgentName, any(), any()) } returns selectedAgentName
                    // no other mention resolution needed
                    coEvery { findAgentByName(selectedAgentName, any(), any()) } returns selectedAgent
                }
            val caseRepository = InMemoryCaseRepository()
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    caseRepository,
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            // First message: explicit @mention
            val firstIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("@$selectedAgentName hello")),
            )
            firstIdle.join()
            service.getById(case.id).status shouldBe CaseStatus.IDLE

            // Wait for run() to fully exit before sending the second message.
            awaitNotRunning(runtime)

            // Second message: no @mention — must stick with selectedAgent.
            // Subscribe before sending so the second IDLE is not missed.
            val secondIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("follow-up question")),
            )
            secondIdle.join()

            agentCallNames shouldBe listOf(selectedAgentName, selectedAgentName)
            // called once per message for the same agent
            verify(
                exactly = 2,
            ) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    selectedAgentName,
                )
            }
        }

        // -------------------------------------------------------------------------
        // @mention parsing: agent name must not include URL or non-ASCII whitespace
        // -------------------------------------------------------------------------

        "@mention followed by a URL selects the agent and ignores the URL" {
            // Regression: MENTION_REGEX used \S+ which captures everything up to the first
            // ASCII whitespace. A non-breaking space (U+00A0) or similar Unicode whitespace
            // between the agent name and the URL would cause the entire string
            // `inspector https://...` to be captured as the agent name.
            //
            // The fix uses [\w-]+ which stops at the first non-word, non-hyphen character,
            // so `@inspector https://example.com` correctly extracts `inspector` only.

            val inspectorName = "inspector"
            val inspectorId = UUID.nameUUIDFromBytes(inspectorName.toByteArray())
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val inspectorAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = inspectorId)
                    every { name } returns inspectorName
                    every { id } returns inspectorId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = inspectorId,
                                    agentName = inspectorName,
                                ),
                            )
                        }
                    }
                }
            val agentService =
                mockk<AgentService> {
                    // Only `inspector` resolves — the full string with URL must NOT be passed here
                    coEvery { resolveAgentName(inspectorName, namespaceId, any()) } returns inspectorName
                    coEvery { findAgentByName(inspectorName, any(), any()) } returns inspectorAgent
                }
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)

            // Regular ASCII space between name and URL — the common case
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("@$inspectorName https://example.com/some/path")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            val persistedEvents = caseEventService.findByParent(case.id)
            // The selected agent must be `inspector`, not `inspector https://...`
            persistedEvents.filterIsInstance<AgentSelectedEvent>().last().agentName shouldBe inspectorName
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    inspectorName,
                )
            }
        }

        // -------------------------------------------------------------------------
        // Chip-form @mention routing (WZ-35031)
        // -------------------------------------------------------------------------

        /** A mock agent named [agentLabel] that records its name in [ran] each time it runs. */
        fun namedAgent(
            agentLabel: String,
            ran: MutableList<String>,
        ): Agent {
            val agentUuid = UUID.nameUUIDFromBytes(agentLabel.toByteArray())
            return mockk<Agent> {
                every { metadata } returns EntityMetadata(id = agentUuid)
                every { name } returns agentLabel
                every { id } returns agentUuid
                every { llmProvider } returns "test-provider"
                every { llmModel } returns "test-model"
                every { run(any<List<CaseEvent>>(), any()) } answers {
                    ran += agentLabel
                    val caseId = firstArg<List<CaseEvent>>().first().caseId
                    flow {
                        emit(
                            AgentFinishedEvent(
                                namespaceId = namespaceId,
                                caseId = caseId,
                                agentId = agentUuid,
                                agentName = agentLabel,
                            ),
                        )
                    }
                }
            }
        }

        /** An [AgentService] that knows exactly [agents], matched by name ignoring case. */
        fun agentServiceKnowing(vararg agents: Agent): AgentService =
            mockk {
                every { resolveAgentName(any(), any(), any()) } answers {
                    agents.firstOrNull { it.name.equals(firstArg<String>(), ignoreCase = true) }?.name
                }
                coEvery { findAgentByName(any(), any(), any()) } answers {
                    agents.first { it.name.equals(firstArg<String>(), ignoreCase = true) }
                }
            }

        /** Sends [text] and waits until the turn it triggers is over and the runtime is idle again. */
        suspend fun sendAndAwaitIdle(
            service: CaseServiceImpl,
            caseId: UUID,
            text: String,
        ) {
            val runtime = service.getCaseRuntime(caseId)
            val awaiter = CoroutineScope(Dispatchers.IO).expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(caseId, userActor, listOf(MessageContent.Text(text)))
            awaiter.join()
            awaitNotRunning(runtime)
        }

        fun chip(label: String): String = "[@$label](#agent=${UUID.randomUUID()})"

        // The label is whatever the composer emits for the agent's name: it is not limited to the
        // characters of the plain `@name` form, and the link target is never what routes.
        listOf("CastingManager", "Casting Manager", "\u00c9ric.v2").forEach { label ->
            "a chip mention of '$label' selects that agent, not the namespace default" {
                val ran = mutableListOf<String>()
                val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val service =
                    buildService(
                        caseEventService = events,
                        agentService = agentServiceKnowing(namedAgent(label, ran), namedAgent(agentName, ran)),
                    )
                val case = service.create(Case(namespaceId = namespaceId))

                sendAndAwaitIdle(service, case.id, "${chip(label)} what can you do?")

                ran shouldBe listOf(label)
                val persisted = events.findByParent(case.id)
                persisted.filterIsInstance<AgentSelectedEvent>().last().agentName shouldBe label
                persisted.filterIsInstance<WarnEvent>() shouldBe emptyList()
            }
        }

        "a chip mention wins over the agent selected on the previous turn" {
            val previousAgentName = "previous-agent"
            val castingManagerName = "Casting Manager"
            val ran = mutableListOf<String>()
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service =
                buildService(
                    caseEventService = events,
                    agentService =
                        agentServiceKnowing(
                            namedAgent(previousAgentName, ran),
                            namedAgent(castingManagerName, ran),
                        ),
                )
            val case = service.create(Case(namespaceId = namespaceId))

            sendAndAwaitIdle(service, case.id, "@$previousAgentName hello")
            sendAndAwaitIdle(service, case.id, "${chip(castingManagerName)} and you?")

            ran shouldBe listOf(previousAgentName, castingManagerName)
            val persisted = events.findByParent(case.id)
            persisted.filterIsInstance<AgentSelectedEvent>().last().agentName shouldBe castingManagerName
            persisted.filterIsInstance<WarnEvent>() shouldBe emptyList()
        }

        "a chip mention of an unknown agent warns and falls back to the namespace default" {
            val ran = mutableListOf<String>()
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service =
                buildService(
                    caseEventService = events,
                    agentService = agentServiceKnowing(namedAgent(agentName, ran)),
                )
            val case = service.create(Case(namespaceId = namespaceId))

            sendAndAwaitIdle(service, case.id, "${chip("Ghost Agent")} hello")

            ran shouldBe listOf(agentName)
            events
                .findByParent(case.id)
                .filterIsInstance<WarnEvent>()
                .single()
                .message shouldBe "Agent 'Ghost Agent' not found or not accessible"
        }

        // A prompt linked to an agent prefixes its own `@agent` to its content, unless the content
        // already carries a mention selectAgent will honour. The chip form used to slip through and
        // was double-prefixed; text starting with an `@` that is not a mention keeps being prefixed.
        val starterConfigId: UUID = UUID.randomUUID()
        listOf(
            "[@Casting Manager](#agent=3f2c) hello" to "[@Casting Manager](#agent=3f2c) hello",
            "@Casting hello" to "@Casting hello",
            "hello" to "@Starter hello",
            "@ hello" to "@Starter @ hello",
            "@@Casting hello" to "@Starter @@Casting hello",
            "@!ric hello" to "@Starter @!ric hello",
            "@\u00e9ric hello" to "@\u00e9ric hello",
        ).forEach { (promptContent, expectedMessage) ->
            "an agent-linked prompt '$promptContent' reaches the conversation as '$expectedMessage'" {
                val agentConfigService: AgentConfigService =
                    mockk {
                        every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers {
                            listOf(AgentConfig(namespaceId = firstArg<UUID>(), name = thirdArg<String?>() ?: "any"))
                        }
                        every { findById(starterConfigId) } returns
                            AgentConfig(
                                metadata = EntityMetadata(id = starterConfigId),
                                namespaceId = namespaceId,
                                name = "Starter",
                            )
                    }
                val prompts =
                    mockk<PromptService>(relaxed = true) {
                        every { findEffective(any(), any()) } returns
                            listOf(
                                Prompt(
                                    name = "starter",
                                    agentConfigId = starterConfigId,
                                    content = listOf(promptContent),
                                ),
                            )
                    }
                val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val ran = mutableListOf<String>()
                val service =
                    buildService(
                        caseEventService = events,
                        agentConfigService = agentConfigService,
                        agentService = agentServiceKnowing(namedAgent(agentName, ran)),
                        promptService = prompts,
                    )
                val case = service.create(Case(namespaceId = namespaceId))

                sendAndAwaitIdle(service, case.id, "/starter")

                events
                    .findByParent(case.id)
                    .filterIsInstance<MessageEvent>()
                    .first { it.actor.role == ActorRole.USER }
                    .content
                    .filterIsInstance<MessageContent.Text>()
                    .single()
                    .content shouldBe expectedMessage
            }
        }

        // -------------------------------------------------------------------------
        // Idle runtime eviction
        // -------------------------------------------------------------------------

        "idle runtime is NOT evicted when client disconnects while agent is still running" {
            // The eviction watcher combines subscriptionCount and statusFlow.
            // If subscriptionCount drops to 0 while status is RUNNING, combine emits false
            // and the grace period never starts — the runtime must survive until the run completes.
            //
            // This test uses a slow agent (200ms delay) so subscriptionCount == 0 and
            // status == RUNNING overlap. The assertion is made immediately after the
            // subscriber disconnects — no timing margin needed.

            val slowAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            delay(200) // simulate a slow agent run
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }

            val service = buildService(agent = slowAgent, idleEvictionGraceMs = 50L)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            // Subscribe just long enough to observe RUNNING, then unsubscribe.
            // This creates the window: subscriptionCount == 0 while status == RUNNING.
            val shortLivedJob =
                scope.launch {
                    withTimeout(8_000) {
                        runtime.events
                            .filterIsInstance<CaseStatusEvent>()
                            .first { it.status == CaseStatus.RUNNING }
                    }
                }
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            shortLivedJob.join() // unsubscribes when RUNNING is seen
            // subscriptionCount is now 0, status is RUNNING — eviction must NOT fire.
            // Assert immediately: statusFlow is RUNNING by construction at this point
            // (shortLivedJob only completed after seeing the RUNNING CaseStatusEvent,
            // and _statusFlow is updated before emitEvent so it is guaranteed RUNNING here).
            service.findActiveRuntime(case.id) shouldBe runtime
            runtime.statusFlow.value shouldBe CaseStatus.RUNNING
        }

        "idle runtime is evicted after all SSE subscribers disconnect and grace period elapses" {
            val service = buildService(idleEvictionGraceMs = 50L)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            // Subscribe, let the case reach IDLE, then unsubscribe.
            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()
            // awaiter job ends, which cancels its coroutine -> subscriptionCount drops to 0.

            // Wait for the grace period + a small margin to let the eviction coroutine run.
            delay(200)

            // The runtime must have been evicted: findActiveRuntime returns null.
            service.findActiveRuntime(case.id) shouldBe null
            // The case itself is still persisted and accessible.
            service.getById(case.id).status shouldBe CaseStatus.IDLE
        }

        "idle runtime is NOT evicted when a new message arrives before grace period elapses" {
            // idleEvictionGraceMs=500 gives us a window to send a second message.
            // The eviction watcher fires when subscriptionCount hits 0 after the first IDLE.
            // A second message arrives within the grace period, making the status RUNNING again.
            // The guard (currentStatus == IDLE) prevents eviction, and we verify the runtime
            // is still alive before the second grace period elapses.
            val service = buildService(idleEvictionGraceMs = 500L)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            // First message -> IDLE
            val firstIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("first")),
            )
            firstIdle.join()
            awaitNotRunning(runtime)

            // Send a second message immediately — the runtime transitions IDLE -> RUNNING
            // before the first grace period elapses, which cancels the first eviction.
            val secondIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("second")),
            )
            secondIdle.join()
            // awaitNotRunning ensures run() has fully exited and the runtime is in a
            // stable IDLE state before we assert. No arbitrary delay needed.
            awaitNotRunning(runtime)

            // Check BEFORE the second grace period elapses.
            // The runtime must still be alive: the first eviction was cancelled by the
            // second message, and the second eviction hasn't fired yet.
            service.findActiveRuntime(case.id) shouldBe runtime
            service.getById(case.id).status shouldBe CaseStatus.IDLE
        }

        "eviction watcher coroutine is terminated after idle eviction" {
            // Regression test for the coroutine-leak fix.
            //
            // Before the fix, the idle eviction path called watcherJobs.remove(caseId)
            // without ?.cancel(). The comment claimed collect{} on the infinite
            // combine(StateFlow, StateFlow) "ends naturally" — it does not. The remove
            // cleared the map entry but left the coroutine suspended in collect forever,
            // retaining the CaseRuntime in its closure — a memory leak.
            //
            // After the fix, watcherJobs.remove(caseId)?.cancel() is used, which is
            // consistent with the terminal-status path in handleStatusChange and
            // correctly terminates the coroutine.
            //
            // This test verifies that after eviction the service scope has no orphan
            // coroutines left over from the watcher.

            val service = buildService(idleEvictionGraceMs = 50L)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            // Subscribe, let the case reach IDLE, then unsubscribe.
            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()
            // awaiter job ends -> subscriptionCount drops to 0.
            // Also wait for run() to fully exit so its coroutine is not counted.
            awaitNotRunning(runtime)

            // Wait for grace period + margin for the watcher to fire and cancel itself.
            delay(200)

            // Runtime was evicted.
            service.findActiveRuntime(case.id) shouldBe null
            // The watcher coroutine must have been cancelled — no orphan coroutines
            // should remain in the service scope for this case.
            service.activeCoroutineCount shouldBe 0
        }

        // -------------------------------------------------------------------------
        // Kill propagation to sub-cases
        // -------------------------------------------------------------------------

        // -------------------------------------------------------------------------
        // startSubCase: delegation depth and linkParentToChild atomicity
        // -------------------------------------------------------------------------

        "startSubCase creates a sub-case and links it to the parent" {
            val service = buildService()
            val parentCase = service.create(Case(namespaceId = namespaceId))

            val runtime =
                service.startSubCase(
                    parentCaseId = parentCase.id,
                    namespaceId = namespaceId,
                    agentName = agentName,
                    task = "do something",
                    userId = userId,
                )

            // A runtime was returned — the sub-case exists and is active
            val subCaseId = runtime.id
            val subCase = service.getById(subCaseId)
            subCase.namespaceId shouldBe namespaceId
            subCase.parentCaseId shouldBe parentCase.id
        }

        "startSubCase persists the trimmed model and clears a blank model" {
            val service = buildService(coroutineContext = StandardTestDispatcher())
            try {
                val parent = service.create(Case(namespaceId = namespaceId))
                for ((input, expected) in listOf("x" to "x", "  x  " to "x", "  " to null)) {
                    val child = service.startSubCase(parent.id, namespaceId, agentName, "work", userId, input)
                    service.getById(child.id).modelName shouldBe expected
                }
            } finally { service.shutdown() }
        }

        "startSubCase rejects an unknown model before persistence permissions or runtime" {
            val repository = spyk(InMemoryCaseRepository())
            val models = mockk<io.whozoss.agentos.aiModel.AiModelService>()
            every { models.findAiModel(namespaceId, "missing") } returns null
            val agentService = mockk<AgentService>(relaxed = true)
            val service = buildService(caseRepository = repository, aiModelService = models,
                agentService = agentService, coroutineContext = StandardTestDispatcher())
            try {
                val parent = service.create(Case(namespaceId = namespaceId))
                clearMocks(repository, permissionService, agentService, answers = false)
                shouldThrow<BadRequestException> {
                    service.startSubCase(parent.id, namespaceId, agentName, "work", userId, "missing")
                }.message shouldContain "Unknown AI model"
                verify(exactly = 0) { repository.save(any()) }
                verify(exactly = 0) { repository.linkParentToChild(any(), any()) }
                verify(exactly = 0) { permissionService.grantPermission(any(), any(), any(), any()) }
                coVerify(exactly = 0) { agentService.findAgentByName(any(), any(), any()) }
            } finally { service.shutdown() }
        }

        "a root case takes the namespace run cost threshold at creation" {
            val service = buildService(namespaceRunCostThreshold = 2.0)

            service.create(Case(namespaceId = namespaceId)).runCostThreshold shouldBe 2.0
        }

        "a delegated sub-case does not take the namespace run cost threshold: its root case's threshold covers it" {
            val service = buildService(namespaceRunCostThreshold = 2.0)
            val parentCase = service.create(Case(namespaceId = namespaceId))

            val runtime =
                service.startSubCase(
                    parentCaseId = parentCase.id,
                    namespaceId = namespaceId,
                    agentName = agentName,
                    task = "do something",
                    userId = userId,
                )

            service.getById(runtime.id).runCostThreshold shouldBe null
        }

        "a sub-case keeps a run cost threshold its creator sets explicitly" {
            val service = buildService(namespaceRunCostThreshold = 2.0)
            val parentCase = service.create(Case(namespaceId = namespaceId))

            val child =
                service.create(Case(namespaceId = namespaceId, parentCaseId = parentCase.id, runCostThreshold = 5.0))

            child.runCostThreshold shouldBe 5.0
        }

        "create links a case to the parent it names" {
            val repository = spyk(InMemoryCaseRepository())
            val service = buildService(caseRepository = repository)
            val parent = service.create(Case(namespaceId = namespaceId))

            val child = service.create(Case(namespaceId = namespaceId, parentCaseId = parent.id))

            child.parentCaseId shouldBe parent.id
            verify(exactly = 1) { repository.linkParentToChild(parent.id, child.id) }
        }

        "create rejects a parent from another namespace" {
            val service = buildService()
            val parent = service.create(Case(namespaceId = namespaceId))

            shouldThrow<BadRequestException> {
                service.create(Case(namespaceId = UUID.randomUUID(), parentCaseId = parent.id))
            }
        }

        "create rejects a parent that does not exist" {
            val service = buildService()

            shouldThrow<ResourceNotFoundException> {
                service.create(Case(namespaceId = namespaceId, parentCaseId = UUID.randomUUID()))
            }
        }

        "a sub-case is checked against its parent before the launch gate is consulted" {
            val gate = mockk<CaseLaunchGate>(relaxed = true)
            val service = buildService(caseLaunchGate = gate)

            shouldThrow<ResourceNotFoundException> {
                service.create(Case(namespaceId = namespaceId, parentCaseId = UUID.randomUUID()))
            }
            verify(exactly = 0) { gate.requireAccepting(any()) }
        }

        "create rejects a parent at the depth limit" {
            val repository = spyk(InMemoryCaseRepository())
            val service = buildService(caseRepository = repository)
            val parent = service.create(Case(namespaceId = namespaceId))
            every { repository.countAncestorDepth(parent.id) } returns 5

            shouldThrow<UnprocessableEntityException> {
                service.create(Case(namespaceId = namespaceId, parentCaseId = parent.id))
            }
            verify(exactly = 1) { repository.countAncestorDepth(parent.id) }
        }

        "create reports an id the storage refuses as a conflict" {
            // Neo4j refuses a versioned node whose id exists, soft-deleted cases included
            // (EmbeddedNeo4jCaseVersionSpec): the service only translates that refusal.
            val repository = spyk(InMemoryCaseRepository())
            every { repository.save(any()) } throws OptimisticLockingFailureException("id taken")
            val service = buildService(caseRepository = repository)

            shouldThrow<ConflictException> { service.create(Case(namespaceId = namespaceId)) }
        }

        "create refuses a soft-deleted parent as if it did not exist" {
            val service = buildService()
            val deletedParent = service.create(Case(namespaceId = namespaceId))
            service.delete(deletedParent.id)

            shouldThrow<ResourceNotFoundException> {
                service.create(Case(namespaceId = namespaceId, parentCaseId = deletedParent.id))
            }
        }

        // -------------------------------------------------------------------------
        // delete: the whole subtree goes with the case (#1922)
        // -------------------------------------------------------------------------

        "delete cascades to sub-cases at every depth" {
            val service = buildService()
            try {
                val root = service.create(Case(namespaceId = namespaceId))
                val child = service.create(Case(namespaceId = namespaceId, parentCaseId = root.id))
                val grandchild = service.create(Case(namespaceId = namespaceId, parentCaseId = child.id))

                service.delete(root.id) shouldBe true

                listOf(root, child, grandchild).forEach { deleted ->
                    service.findById(deleted.id).shouldBeNull()
                    service.findById(deleted.id, withRemoved = true).shouldNotBeNull().metadata.removed shouldBe true
                }
            } finally {
                service.shutdown()
            }
        }

        "delete also removes sub-cases in a terminal status" {
            val repository = InMemoryCaseRepository()
            val service = buildService(caseRepository = repository)
            try {
                val root = service.create(Case(namespaceId = namespaceId))
                val killed = repository.save(Case(namespaceId = namespaceId, parentCaseId = root.id, status = CaseStatus.KILLED))
                val errored = repository.save(Case(namespaceId = namespaceId, parentCaseId = root.id, status = CaseStatus.ERROR))
                val idle = repository.save(Case(namespaceId = namespaceId, parentCaseId = root.id, status = CaseStatus.IDLE))

                service.delete(root.id) shouldBe true

                listOf(killed, errored, idle).forEach { service.findById(it.id).shouldBeNull() }
                // A sub-case that already ended keeps the status it ended with.
                service.findById(killed.id, withRemoved = true).shouldNotBeNull().status shouldBe CaseStatus.KILLED
                service.findById(errored.id, withRemoved = true).shouldNotBeNull().status shouldBe CaseStatus.ERROR
            } finally {
                service.shutdown()
            }
        }

        "delete kills a running sub-case before removing it" {
            val service = buildService()
            try {
                val root = service.create(Case(namespaceId = namespaceId))
                val child = service.create(Case(namespaceId = namespaceId, parentCaseId = root.id))
                service.findActiveRuntime(child.id).shouldNotBeNull()

                service.delete(root.id) shouldBe true

                service.findActiveRuntime(child.id).shouldBeNull()
                service.findActiveRuntime(root.id).shouldBeNull()
                val removedChild = service.findById(child.id, withRemoved = true).shouldNotBeNull()
                removedChild.status shouldBe CaseStatus.KILLED
                removedChild.metadata.removed shouldBe true
            } finally {
                service.shutdown()
            }
        }

        "deleting a sub-case leaves its parent and siblings intact" {
            val service = buildService()
            try {
                val root = service.create(Case(namespaceId = namespaceId))
                val child = service.create(Case(namespaceId = namespaceId, parentCaseId = root.id))
                val sibling = service.create(Case(namespaceId = namespaceId, parentCaseId = root.id))
                val grandchild = service.create(Case(namespaceId = namespaceId, parentCaseId = child.id))

                service.delete(child.id) shouldBe true

                service.findById(child.id).shouldBeNull()
                service.findById(grandchild.id).shouldBeNull()
                service.findById(root.id).shouldNotBeNull()
                service.findById(sibling.id).shouldNotBeNull()
            } finally {
                service.shutdown()
            }
        }

        "delete of an unknown or already removed case returns false and removes nothing else" {
            val service = buildService()
            try {
                val root = service.create(Case(namespaceId = namespaceId))
                val child = service.create(Case(namespaceId = namespaceId, parentCaseId = root.id))

                service.delete(UUID.randomUUID()) shouldBe false
                service.delete(root.id) shouldBe true
                service.delete(root.id) shouldBe false

                service.findById(child.id).shouldBeNull()
            } finally {
                service.shutdown()
            }
        }

        "create refuses a worktree choice for a sub-case, which shares its root's" {
            listOf(true, false).forEach { worktree ->
                val repository = spyk(InMemoryCaseRepository())
                val service = buildService(caseRepository = repository)
                val parent = service.create(Case(namespaceId = namespaceId))

                shouldThrow<BadRequestException> {
                    service.create(Case(namespaceId = namespaceId, parentCaseId = parent.id), worktree)
                }
                verify(exactly = 1) { repository.save(any()) }
            }
        }

        "create refuses a requested worktree where Git workspaces are not enabled" {
            val repository = spyk(InMemoryCaseRepository())
            val service = buildService(caseRepository = repository)

            shouldThrow<ConflictException> { service.create(Case(namespaceId = namespaceId), worktree = true) }
                .message shouldBe
                "Cannot create a worktree for this case: Git workspaces are not enabled on this instance"
            verify(exactly = 0) { repository.save(any()) }
        }

        "create hands the creator's worktree choice to the workspace provisioning" {
            listOf(null, true, false).forEach { worktree ->
                val provisioning =
                    mockk<CaseWorkspaceProvisioning> {
                        every { aroundCreation<Case>(any(), any(), any()) } answers { thirdArg<() -> Case>()() }
                        every { onCaseCreated(any(), any()) } just Runs
                    }
                val service = buildService(caseWorkspaceProvisioning = provisioning)
                val case = Case(namespaceId = namespaceId)

                service.create(case, worktree)

                verify(exactly = 1) { provisioning.aroundCreation<Case>(case, worktree, any()) }
                verify(exactly = 1) { provisioning.onCaseCreated(match { it.id == case.id }, worktree) }
            }
        }

        "startSubCase propagates exception when linkParentToChild fails" {
            // Uses a mockk CaseRepository that delegates all operations to InMemoryCaseRepository
            // but throws on linkParentToChild.
            // Before the refacto, this exception was swallowed by runCatching — the sub-case
            // would be created and the error silently logged.
            // After the refacto, the exception propagates to the caller.
            val delegate = InMemoryCaseRepository()
            val throwingRepo =
                mockk<CaseRepository> {
                    every { save(any()) } answers { delegate.save(firstArg()) }
                    every { findByIds(any(), any()) } answers { delegate.findByIds(firstArg(), secondArg()) }
                    every { findByParent(any()) } answers { delegate.findByParent(firstArg()) }
                    every { delete(any()) } answers { delegate.delete(firstArg()) }
                    every { deleteByParent(any()) } answers { delegate.deleteByParent(firstArg()) }
                    every { findAccessibleByUserInNamespace(any(), any()) } answers {
                        delegate.findAccessibleByUserInNamespace(firstArg(), secondArg())
                    }
                    every { findConcerningUser(any()) } answers { delegate.findConcerningUser(firstArg()) }
                    every { findConcerningUserInNamespace(any(), any()) } answers {
                        delegate.findConcerningUserInNamespace(firstArg(), secondArg())
                    }
                    every { findActiveByParentCaseId(any()) } answers { delegate.findActiveByParentCaseId(firstArg()) }
                    every { findActiveDescendants(any()) } answers { delegate.findActiveDescendants(firstArg()) }
                    every { findDescendants(any()) } answers { delegate.findDescendants(firstArg()) }
                    every { countAncestorDepth(any()) } answers { delegate.countAncestorDepth(firstArg()) }
                    every { linkParentToChild(any(), any()) } throws RuntimeException("simulated Neo4j link failure")
                }
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns finishingAgent()
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    throwingRepo,
                    CaseEventServiceImpl(InMemoryCaseEventRepository()),
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val parentCase = service.create(Case(namespaceId = namespaceId))

            shouldThrow<RuntimeException> {
                service.startSubCase(
                    parentCaseId = parentCase.id,
                    namespaceId = namespaceId,
                    agentName = agentName,
                    task = "do something",
                    userId = userId,
                )
            }
        }

        "sessionContext passed to addMessage is present on the first MessageEvent" {
            // Verifies that the sessionContext provided at addMessage time is persisted on
            // the MessageEvent, so downstream consumers (e.g. LLM prompt builders) can read it.
            val receivedEvents = CompletableDeferred<List<CaseEvent>>()
            val capturingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val events = firstArg<List<CaseEvent>>()
                        receivedEvents.complete(events)
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = events.first().caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }
            val service = buildService(agent = capturingAgent)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val sessionCtx = mapOf("preferredLanguage" to "it", "talentId" to "t99")
            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("@$agentName hello")),
                sessionContext = sessionCtx,
            )
            awaiter.join()

            val allEvents = withTimeout(8_000) { receivedEvents.await() }
            val messageEvent = allEvents.filterIsInstance<MessageEvent>().first { it.actor.role == ActorRole.USER }
            messageEvent.sessionContext shouldBe sessionCtx
        }

        // -------------------------------------------------------------------------
        // reopenCase: terminal -> IDLE transitions
        // -------------------------------------------------------------------------

        listOf(CaseStatus.KILLED, CaseStatus.ERROR).forEach { terminalStatus ->
            "reopenCase transitions a $terminalStatus case back to IDLE and persists a CaseStatusEvent" {
                val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val caseRepository = InMemoryCaseRepository()
                val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
                val case = service.create(Case(namespaceId = namespaceId))
                // Drive to the target terminal status via the repository directly so the
                // test does not depend on the kill machinery or any other service path.
                caseRepository.save(caseRepository.findByIds(listOf(case.id)).single().copy(status = terminalStatus))
                service.getById(case.id).status shouldBe terminalStatus

                val reopened = service.reopenCase(case.id)

                reopened.status shouldBe CaseStatus.IDLE
                service.getById(case.id).status shouldBe CaseStatus.IDLE
                // A CaseStatusEvent with IDLE must have been persisted
                caseEventService
                    .findByParent(case.id)
                    .filterIsInstance<CaseStatusEvent>()
                    .last()
                    .status shouldBe CaseStatus.IDLE
            }
        }

        "a status change of a sub-case tells the clients to reload the case list of its namespace" {
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseRepository = caseRepository)
            try {
                val parent = service.create(Case(namespaceId = namespaceId))
                val child =
                    caseRepository.save(
                        Case(namespaceId = namespaceId, parentCaseId = parent.id, status = CaseStatus.KILLED),
                    )
                clearMocks(caseListUpdateBroadcaster, answers = false)

                service.reopenCase(child.id)

                service.getById(child.id).status shouldBe CaseStatus.IDLE
                verify(exactly = 1) { caseListUpdateBroadcaster.publishCaseUpdated(namespaceId) }
            } finally {
                service.shutdown()
            }
        }

        "a status change of a root case does not tell the clients to reload the case list" {
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseRepository = caseRepository)
            try {
                val root = caseRepository.save(Case(namespaceId = namespaceId, status = CaseStatus.KILLED))
                clearMocks(caseListUpdateBroadcaster, answers = false)

                service.reopenCase(root.id)

                service.getById(root.id).status shouldBe CaseStatus.IDLE
                verify(exactly = 0) { caseListUpdateBroadcaster.publishCaseUpdated(any()) }
            } finally {
                service.shutdown()
            }
        }

        "reopenCase of a non-terminal case throws ConflictException" {
            val service = buildService()
            val case = service.create(Case(namespaceId = namespaceId))
            // Case starts in CREATED status — not terminal
            shouldThrow<io.whozoss.agentos.exception.ConflictException> {
                service.reopenCase(case.id)
            }
        }

        "reopenCase of an IDLE case throws ConflictException" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(caseEventService = caseEventService)
            val case = service.create(Case(namespaceId = namespaceId))
            // Drive to IDLE via a normal message + agent run
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)
            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(case.id, userActor, listOf(MessageContent.Text("hello")))
            awaiter.join()
            service.getById(case.id).status shouldBe CaseStatus.IDLE

            shouldThrow<io.whozoss.agentos.exception.ConflictException> {
                service.reopenCase(case.id)
            }
        }

        "reopenCase of an unknown case throws ResourceNotFoundException" {
            val service = buildService()
            shouldThrow<ResourceNotFoundException> {
                service.reopenCase(UUID.randomUUID())
            }
        }

        "reopenCase is blocked when the launch gate vetoes it" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val blockingGate =
                object : CaseLaunchGate {
                    override fun launchDecision(caseId: UUID): LaunchDecision = LaunchDecision.Admit

                    override fun requireReopenable(caseId: UUID): Unit =
                        throw io.whozoss.agentos.exception
                            .ConflictException("The workspace is being removed or has been removed")
                }
            val service = buildService(caseEventService = caseEventService, caseLaunchGate = blockingGate)
            val case = service.create(Case(namespaceId = namespaceId))
            service.killCase(case.id)
            service.getById(case.id).status shouldBe CaseStatus.KILLED

            shouldThrow<io.whozoss.agentos.exception.ConflictException> {
                service.reopenCase(case.id)
            }
            // Status must not have changed
            service.getById(case.id).status shouldBe CaseStatus.KILLED
        }

        // -------------------------------------------------------------------------
        // rewindCase: soft-delete a user message and everything after it (#1759)
        // -------------------------------------------------------------------------

        /** An agent that records the history it is given on each run, then finishes. */
        fun recordingAgent(histories: MutableList<List<CaseEvent>>): Agent =
            mockk<Agent> {
                every { metadata } returns EntityMetadata(id = agentId)
                every { name } returns agentName
                every { id } returns agentId
                every { llmProvider } returns "test-provider"
                every { llmModel } returns "test-model"
                every { run(any<List<CaseEvent>>(), any()) } answers {
                    val events = firstArg<List<CaseEvent>>()
                    histories.add(events)
                    flow {
                        emit(
                            AgentFinishedEvent(
                                namespaceId = namespaceId,
                                caseId = events.first().caseId,
                                agentId = agentId,
                                agentName = agentName,
                            ),
                        )
                    }
                }
            }

        fun userMessage(
            caseId: UUID,
            text: String,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = userActor,
            content = listOf(MessageContent.Text(text)),
        )

        fun userTexts(events: List<CaseEvent>): List<String> =
            events
                .filterIsInstance<MessageEvent>()
                .filter { it.actor.role == ActorRole.USER }
                .flatMap { it.content.filterIsInstance<MessageContent.Text>().map { c -> c.content } }

        /** Persists a case straight in [status] with two completed turns, without any live runtime. */
        fun seedTwoTurns(
            caseRepository: CaseRepository,
            caseEventService: CaseEventService,
            status: CaseStatus = CaseStatus.IDLE,
        ): Triple<Case, MessageEvent, MessageEvent> {
            val case = caseRepository.save(Case(namespaceId = namespaceId, status = status))
            val first = caseEventService.create(userMessage(case.id, "first")) as MessageEvent
            caseEventService.create(
                AgentSelectedEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    agentId = agentId,
                    agentName = agentName,
                ),
            )
            caseEventService.create(
                AgentFinishedEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    agentId = agentId,
                    agentName = agentName,
                ),
            )
            val second = caseEventService.create(userMessage(case.id, "second")) as MessageEvent
            caseEventService.create(
                AgentSelectedEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    agentId = agentId,
                    agentName = agentName,
                ),
            )
            caseEventService.create(
                AgentFinishedEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    agentId = agentId,
                    agentName = agentName,
                ),
            )
            return Triple(case, first, second)
        }

        "rewindCase on an idle case with a live runtime drops the message and what follows, in persistence and in the runtime history" {
            val histories = mutableListOf<List<CaseEvent>>()
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(agent = recordingAgent(histories), caseEventService = caseEventService)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val runtime = service.getCaseRuntime(case.id)
                val scope = CoroutineScope(Dispatchers.IO)

                listOf("first", "second").forEach { text ->
                    val idle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
                    awaitSubscribers(runtime)
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text(text)))
                    idle.join()
                    awaitNotRunning(runtime)
                }
                val before = caseEventService.findByParent(case.id)
                val second =
                    before
                        .filterIsInstance<MessageEvent>()
                        .single { it.content == listOf(MessageContent.Text("second")) }
                val removedIds = before.dropWhile { it.id != second.id }.map { it.id }.toSet()

                val rewound = service.rewindCase(case.id, second.id)

                rewound.status shouldBe CaseStatus.IDLE
                val after = caseEventService.findByParent(case.id)
                after.map { it.id }.any { it in removedIds } shouldBe false
                userTexts(after) shouldBe listOf("first")
                after.last().shouldBeInstanceOf<CaseStatusEvent>().status shouldBe CaseStatus.IDLE

                // The live runtime no longer sends the removed turn to the agent.
                val idle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
                awaitSubscribers(runtime)
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("third")))
                idle.join()
                userTexts(histories.last()) shouldBe listOf("first", "third")
            } finally {
                service.shutdown()
            }
        }

        "rewindCase on a case without a live runtime leaves a shortened history for the next rehydration" {
            val histories = mutableListOf<List<CaseEvent>>()
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service =
                buildService(
                    agent = recordingAgent(histories),
                    caseEventService = caseEventService,
                    caseRepository = caseRepository,
                )
            try {
                val (case, _, second) = seedTwoTurns(caseRepository, caseEventService)
                service.findActiveRuntime(case.id) shouldBe null

                service.rewindCase(case.id, second.id).status shouldBe CaseStatus.IDLE

                userTexts(caseEventService.findByParent(case.id)) shouldBe listOf("first")
                caseEventService.findByParent(case.id).last().shouldBeInstanceOf<CaseStatusEvent>()
                // No runtime was created just to rewind.
                service.findActiveRuntime(case.id) shouldBe null

                val runtime = service.getCaseRuntime(case.id)
                val idle = CoroutineScope(Dispatchers.IO).expectCaseStatus(runtime, CaseStatus.IDLE)
                awaitSubscribers(runtime)
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("third")))
                idle.join()
                userTexts(histories.last()) shouldBe listOf("first", "third")
            } finally {
                service.shutdown()
            }
        }

        "rewindCase to the first message empties the conversation" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, first, _) = seedTwoTurns(caseRepository, caseEventService)

                service.rewindCase(case.id, first.id)

                val remaining = caseEventService.findByParent(case.id)
                userTexts(remaining) shouldBe emptyList()
                remaining.single().shouldBeInstanceOf<CaseStatusEvent>().status shouldBe CaseStatus.IDLE
            } finally {
                service.shutdown()
            }
        }

        listOf(CaseStatus.RUNNING, CaseStatus.PENDING, CaseStatus.KILLED, CaseStatus.ERROR).forEach { status ->
            "rewindCase of a $status case throws ConflictException and removes nothing" {
                val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val caseRepository = InMemoryCaseRepository()
                val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
                try {
                    val (case, _, second) = seedTwoTurns(caseRepository, caseEventService, status)
                    val eventCount = caseEventService.findByParent(case.id).size

                    shouldThrow<ConflictException> { service.rewindCase(case.id, second.id) }

                    caseEventService.findByParent(case.id).size shouldBe eventCount
                    service.getById(case.id).status shouldBe status
                } finally {
                    service.shutdown()
                }
            }
        }

        "rewindCase of an unknown case throws ResourceNotFoundException" {
            val service = buildService()
            shouldThrow<ResourceNotFoundException> { service.rewindCase(UUID.randomUUID(), UUID.randomUUID()) }
        }

        "rewindCase refuses an unknown, a removed or a foreign event with ResourceNotFoundException" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, _, second) = seedTwoTurns(caseRepository, caseEventService)
                val (_, _, foreign) = seedTwoTurns(caseRepository, caseEventService)
                caseEventService.delete(second.id)
                val eventCount = caseEventService.findByParent(case.id).size

                shouldThrow<ResourceNotFoundException> { service.rewindCase(case.id, UUID.randomUUID()) }
                shouldThrow<ResourceNotFoundException> { service.rewindCase(case.id, second.id) }
                shouldThrow<ResourceNotFoundException> { service.rewindCase(case.id, foreign.id) }

                caseEventService.findByParent(case.id).size shouldBe eventCount
                userTexts(caseEventService.findByParent(foreign.caseId)) shouldBe listOf("first", "second")
            } finally {
                service.shutdown()
            }
        }

        "rewindCase refuses an agent message and a non-message event with BadRequestException" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, _, _) = seedTwoTurns(caseRepository, caseEventService)
                val agentMessage =
                    caseEventService.create(
                        MessageEvent(
                            namespaceId = namespaceId,
                            caseId = case.id,
                            actor = Actor(id = agentId.toString(), displayName = agentName, role = ActorRole.AGENT),
                            content = listOf(MessageContent.Text("answer")),
                        ),
                    )
                val selected = caseEventService.findByParent(case.id).first { it is AgentSelectedEvent }
                val eventCount = caseEventService.findByParent(case.id).size

                shouldThrow<BadRequestException> { service.rewindCase(case.id, agentMessage.id) }
                shouldThrow<BadRequestException> { service.rewindCase(case.id, selected.id) }

                caseEventService.findByParent(case.id).size shouldBe eventCount
            } finally {
                service.shutdown()
            }
        }

        "rewindCase is refused while an admitted launch has not started yet" {
            val gate = TestLaunchGate().also { it.open = true }
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(caseLaunchGate = gate, caseEventService = caseEventService)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val runtime = service.getCaseRuntime(case.id)
                synchronized(runtime) {
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("admitted")))
                    service.hasRunningExecutions(listOf(case.id)) shouldBe true
                    val message = caseEventService.findByParent(case.id).filterIsInstance<MessageEvent>().single()

                    shouldThrow<ConflictException> { service.rewindCase(case.id, message.id) }
                }
            } finally {
                service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // deleteMessage: hard-delete one message of an idle case (#1983)
        // -------------------------------------------------------------------------

        fun agentReply(
            caseId: UUID,
            text: String,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor(id = agentId.toString(), displayName = agentName, role = ActorRole.AGENT),
            content = listOf(MessageContent.Text(text)),
        )

        "deleteMessage hard-deletes a user message of its author in the store and in the live runtime, and tells the clients" {
            val histories = mutableListOf<List<CaseEvent>>()
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(agent = recordingAgent(histories), caseEventService = caseEventService)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val runtime = service.getCaseRuntime(case.id)
                val scope = CoroutineScope(Dispatchers.IO)
                listOf("first", "second").forEach { text ->
                    val idle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
                    awaitSubscribers(runtime)
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text(text)))
                    idle.join()
                    awaitNotRunning(runtime)
                }
                val first =
                    caseEventService
                        .findByParent(case.id)
                        .filterIsInstance<MessageEvent>()
                        .single { it.content == listOf(MessageContent.Text("first")) }
                val received = CopyOnWriteArrayList<CaseEvent>()
                val collector = scope.launch { runtime.events.collect { received.add(it) } }
                awaitSubscribers(runtime)

                service.deleteMessage(case.id, first.id, userId.toString()) shouldBe listOf(first.id)

                withTimeout(3_000) { while (received.none { it is MessageDeletedEvent }) delay(10) }
                collector.cancel()
                // Physically gone, even for a read that includes the removed events.
                caseEventService.findByParent(case.id).none { it.id == first.id } shouldBe true
                caseEventService.findByIds(listOf(first.id), withRemoved = true) shouldBe emptyList()
                runtime.conversationSnapshot().none { it.id == first.id } shouldBe true
                // The event that told the clients is transient: it is emitted, never stored.
                val told = received.filterIsInstance<MessageDeletedEvent>().single()
                told.messageId shouldBe first.id
                told.deletedEventIds shouldBe listOf(first.id)
                told.caseId shouldBe case.id
                caseEventService.findByParent(case.id).none { it is MessageDeletedEvent } shouldBe true
                service.getById(case.id).status shouldBe CaseStatus.IDLE

                // The agent no longer sees it from the next run on.
                val idle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
                awaitSubscribers(runtime)
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("third")))
                idle.join()
                userTexts(histories.last()) shouldBe listOf("second", "third")
            } finally {
                service.shutdown()
            }
        }

        "deleteMessage on a case without a live runtime leaves the shortened history for the next rehydration" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, first, _) = seedTwoTurns(caseRepository, caseEventService)

                service.deleteMessage(case.id, first.id, userId.toString())

                userTexts(caseEventService.findByParent(case.id)) shouldBe listOf("second")
                // No runtime was created just to delete a message.
                service.findActiveRuntime(case.id) shouldBe null
                userTexts(service.getCaseRuntime(case.id).conversationSnapshot()) shouldBe listOf("second")
            } finally {
                service.shutdown()
            }
        }

        "deleteMessage lets any case writer delete an agent message, whoever they are" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, _, _) = seedTwoTurns(caseRepository, caseEventService)
                val reply = caseEventService.create(agentReply(case.id, "answer"))
                val teammate = UUID.randomUUID().toString()

                service.deleteMessage(case.id, reply.id, teammate) shouldBe listOf(reply.id)

                caseEventService.findByIds(listOf(reply.id), withRemoved = true) shouldBe emptyList()
                userTexts(caseEventService.findByParent(case.id)) shouldBe listOf("first", "second")
            } finally {
                service.shutdown()
            }
        }

        "deleteMessage refuses a user message of someone else with AccessDeniedException and deletes nothing" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, first, _) = seedTwoTurns(caseRepository, caseEventService)
                val eventCount = caseEventService.findByParent(case.id).size

                shouldThrow<org.springframework.security.access.AccessDeniedException> {
                    service.deleteMessage(case.id, first.id, UUID.randomUUID().toString())
                }

                caseEventService.findByParent(case.id).size shouldBe eventCount
            } finally {
                service.shutdown()
            }
        }

        listOf(CaseStatus.RUNNING, CaseStatus.PENDING, CaseStatus.KILLED, CaseStatus.ERROR).forEach { status ->
            "deleteMessage of a $status case throws ConflictException and deletes nothing" {
                val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val caseRepository = InMemoryCaseRepository()
                val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
                try {
                    val (case, first, _) = seedTwoTurns(caseRepository, caseEventService, status)
                    val eventCount = caseEventService.findByParent(case.id).size

                    shouldThrow<ConflictException> { service.deleteMessage(case.id, first.id, userId.toString()) }

                    caseEventService.findByParent(case.id).size shouldBe eventCount
                } finally {
                    service.shutdown()
                }
            }
        }

        "deleteMessage is refused while an admitted launch has not started yet" {
            val gate = TestLaunchGate().also { it.open = true }
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service = buildService(caseLaunchGate = gate, caseEventService = caseEventService)
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val runtime = service.getCaseRuntime(case.id)
                synchronized(runtime) {
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("admitted")))
                    service.hasRunningExecutions(listOf(case.id)) shouldBe true
                    val message = caseEventService.findByParent(case.id).filterIsInstance<MessageEvent>().single()

                    shouldThrow<ConflictException> { service.deleteMessage(case.id, message.id, userId.toString()) }

                    caseEventService.findByParent(case.id).any { it.id == message.id } shouldBe true
                }
            } finally {
                service.shutdown()
            }
        }

        "deleteMessage of an unknown case throws ResourceNotFoundException" {
            val service = buildService()
            shouldThrow<ResourceNotFoundException> {
                service.deleteMessage(UUID.randomUUID(), UUID.randomUUID(), userId.toString())
            }
        }

        "deleteMessage refuses an unknown or a foreign event with ResourceNotFoundException" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, _, _) = seedTwoTurns(caseRepository, caseEventService)
                val (_, _, foreign) = seedTwoTurns(caseRepository, caseEventService)
                val eventCount = caseEventService.findByParent(case.id).size

                shouldThrow<ResourceNotFoundException> { service.deleteMessage(case.id, UUID.randomUUID(), userId.toString()) }
                shouldThrow<ResourceNotFoundException> { service.deleteMessage(case.id, foreign.id, userId.toString()) }

                caseEventService.findByParent(case.id).size shouldBe eventCount
                userTexts(caseEventService.findByParent(foreign.caseId)) shouldBe listOf("first", "second")
            } finally {
                service.shutdown()
            }
        }

        "deleteMessage refuses a non-message event with BadRequestException" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, _, _) = seedTwoTurns(caseRepository, caseEventService)
                val selected = caseEventService.findByParent(case.id).first { it is AgentSelectedEvent }
                val eventCount = caseEventService.findByParent(case.id).size

                shouldThrow<BadRequestException> { service.deleteMessage(case.id, selected.id, userId.toString()) }

                caseEventService.findByParent(case.id).size shouldBe eventCount
            } finally {
                service.shutdown()
            }
        }

        "deleteMessage refuses a message that a re-run cut out of the conversation with ResourceNotFoundException" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, _, second) = seedTwoTurns(caseRepository, caseEventService)
                caseEventService.create(userMessage(case.id, "second, edited").copy(rerunOf = second.id))
                val eventCount = caseEventService.findByParent(case.id).size

                shouldThrow<ResourceNotFoundException> { service.deleteMessage(case.id, second.id, userId.toString()) }

                caseEventService.findByParent(case.id).size shouldBe eventCount
            } finally {
                service.shutdown()
            }
        }

        "deleteMessage of a re-run does not bring the events it had cut out back into the conversation" {
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val caseRepository = InMemoryCaseRepository()
            val service = buildService(caseEventService = caseEventService, caseRepository = caseRepository)
            try {
                val (case, first, second) = seedTwoTurns(caseRepository, caseEventService)
                val rerun = caseEventService.create(userMessage(case.id, "second, edited").copy(rerunOf = second.id))
                caseEventService.create(AgentSelectedEvent(namespaceId = namespaceId, caseId = case.id, agentId = agentId, agentName = agentName))
                caseEventService.create(AgentFinishedEvent(namespaceId = namespaceId, caseId = case.id, agentId = agentId, agentName = agentName))
                val runtime = service.getCaseRuntime(case.id)
                val before = runtime.conversationSnapshot()
                val cutOut = caseEventService.findByParent(case.id).filter { e -> before.none { it.id == e.id } }
                cutOut.isNotEmpty() shouldBe true

                val deleted = service.deleteMessage(case.id, rerun.id, userId.toString())

                deleted.first() shouldBe rerun.id
                deleted.toSet() shouldBe setOf(rerun.id) + cutOut.map { it.id }
                // The conversation is what it was minus the re-run: the replaced message does not come back.
                runtime.conversationSnapshot().map { it.id } shouldBe before.map { it.id }.filter { it != rerun.id }
                userTexts(runtime.conversationSnapshot()) shouldBe listOf("first")
                val stored = caseEventService.findByParent(case.id)
                stored.none { it.id == second.id || it.id == rerun.id } shouldBe true
                stored.any { it.id == first.id } shouldBe true
                caseEventService.findByIds(deleted, withRemoved = true) shouldBe emptyList()
            } finally {
                service.shutdown()
            }
        }

        "killing a parent case also kills its active sub-cases" {
            // Verifies that killCase propagates depth-first to sub-cases created by
            // delegation. The parent is killed; both sub-cases must reach KILLED status
            // even though only the parent was explicitly killed.

            val service = buildService()

            val parentCase = service.create(Case(namespaceId = namespaceId))
            // Create two sub-cases linked to the parent via parentCaseId
            val subCase1 = service.create(Case(namespaceId = namespaceId, parentCaseId = parentCase.id))
            val subCase2 = service.create(Case(namespaceId = namespaceId, parentCaseId = parentCase.id))

            service.killCase(parentCase.id)

            service.getById(parentCase.id).status shouldBe CaseStatus.KILLED
            service.getById(subCase1.id).status shouldBe CaseStatus.KILLED
            service.getById(subCase2.id).status shouldBe CaseStatus.KILLED
        }

        "killing a parent case kills nested sub-sub-cases recursively" {
            val service = buildService()

            val parentCase = service.create(Case(namespaceId = namespaceId))
            val subCase = service.create(Case(namespaceId = namespaceId, parentCaseId = parentCase.id))
            val subSubCase = service.create(Case(namespaceId = namespaceId, parentCaseId = subCase.id))

            service.killCase(parentCase.id)

            service.getById(parentCase.id).status shouldBe CaseStatus.KILLED
            service.getById(subCase.id).status shouldBe CaseStatus.KILLED
            service.getById(subSubCase.id).status shouldBe CaseStatus.KILLED
        }

        "idle runtime is NOT evicted while SSE subscribers remain connected" {
            // The eviction watcher only fires when subscriptionCount == 0.
            // We keep a subscriber alive so subscriptionCount never reaches 0.
            val service = buildService(idleEvictionGraceMs = 50L)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            // Keep a long-lived subscriber open so subscriptionCount stays > 0.
            val longLivedJob =
                scope.launch {
                    withTimeout(5_000) {
                        runtime.events.collect { /* keep alive */ }
                    }
                }

            // Wait well past idleEvictionTimeoutMs to confirm no eviction happened.
            delay(300)

            service.findActiveRuntime(case.id) shouldBe runtime

            longLivedJob.cancel()
        }

        "@mention followed by a URL with non-breaking space selects the agent and ignores the URL" {
            // Non-breaking space (U+00A0) is not matched by \s in Java/Kotlin regex,
            // so \S+ would consume the entire `inspector\u00A0https://...` string.
            // The fix [\w-]+ stops at the non-breaking space (which is not \w or -).

            val inspectorName = "inspector"
            val inspectorId = UUID.nameUUIDFromBytes(inspectorName.toByteArray())
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val inspectorAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = inspectorId)
                    every { name } returns inspectorName
                    every { id } returns inspectorId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = inspectorId,
                                    agentName = inspectorName,
                                ),
                            )
                        }
                    }
                }
            val agentService =
                mockk<AgentService> {
                    coEvery { resolveAgentName(inspectorName, namespaceId, any()) } returns inspectorName
                    coEvery { findAgentByName(inspectorName, any(), any()) } returns inspectorAgent
                }
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)

            // Non-breaking space (U+00A0) — the pathological case that triggered the bug
            val messageWithNbsp = "@$inspectorName\u00A0https://example.com/some/path"
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text(messageWithNbsp)),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            val persistedEvents = caseEventService.findByParent(case.id)
            persistedEvents.filterIsInstance<AgentSelectedEvent>().last().agentName shouldBe inspectorName
            verify(exactly = 1) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    inspectorName,
                )
            }
        }

        "agent runs once per message when two messages are sent sequentially" {
            var runCallCount = 0
            val countingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        runCallCount++
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }

            val service = buildService(countingAgent)
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            // First message
            val firstIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("first")),
            )
            firstIdle.join()
            service.getById(case.id).status shouldBe CaseStatus.IDLE
            runCallCount shouldBe 1

            // Wait until run() has fully exited (runInFlight cleared) before sending
            // the second message. The runtime stays alive (IDLE is non-terminal), but
            // run() must have exited so the AtomicBoolean guard allows re-entry.
            awaitNotRunning(runtime)

            // Second message — subscribe before sending so the second IDLE is not missed.
            val secondIdle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("second")),
            )
            secondIdle.join()

            runCallCount shouldBe 2
            service.getById(case.id).status shouldBe CaseStatus.IDLE
            verify(exactly = 2) {
                allowAllAgentConfigService.findDeployedByNamespaceIdAndUserIdAndName(
                    namespaceId,
                    userId,
                    agentName,
                )
            }
        }

        // -------------------------------------------------------------------------
        // Parent delegation observations are durable/live, but never re-enter runtime state
        // -------------------------------------------------------------------------

        "emitParentEvent persists and broadcasts an observation without restarting the parent automaton" {
            var runCallCount = 0
            val countingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        runCallCount++
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }
            val eventStore = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns countingAgent
                }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    eventStore,
                    mockk<UserService> { every { findById(userId) } returns activeUser },
                    namespaceService,
                    CaseConfigProperties(idleEvictionGraceMs = 10_000),
                    permissionService,
                    promptServiceMock,
                    noOpCaseNamingService,
                    LimitsConfigProperties(),
                    UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val parent = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(parent.id)
            val scope = CoroutineScope(Dispatchers.IO)
            val idle = scope.expectCaseStatus(runtime, CaseStatus.IDLE)
            awaitSubscribers(runtime)
            service.addMessage(parent.id, userActor, listOf(MessageContent.Text("hello")))
            idle.join()
            awaitNotRunning(runtime)

            val observed =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val collector =
                scope.launch {
                    withTimeout(5_000) {
                        runtime.events.filterIsInstance<SubCaseStartedEvent>().first()
                        observed.set(true)
                    }
                }
            awaitSubscribers(runtime)
            service.emitParentEvent(
                SubCaseStartedEvent(
                    namespaceId = namespaceId,
                    caseId = parent.id,
                    delegationId = UUID.randomUUID(),
                    toolRequestId = "request-1",
                    subCaseId = UUID.randomUUID(),
                    agentName = "child",
                    task = "work",
                    resumed = false,
                ),
            )
            collector.join()

            observed.get() shouldBe true
            runCallCount shouldBe 1
            eventStore.findByParent(parent.id).filterIsInstance<SubCaseStartedEvent>().size shouldBe 1
            eventStore.findByParent(parent.id).filterIsInstance<AgentFinishedEvent>().size shouldBe 1
            runtime.statusFlow.value shouldBe CaseStatus.IDLE
        }

        // -------------------------------------------------------------------------
        // Delegation timeout: an inactivity budget, after which the sub-case is stopped, not killed
        // -------------------------------------------------------------------------

        fun agentAnswer(
            caseId: UUID,
            text: String,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor(id = agentId.toString(), displayName = agentName, role = ActorRole.AGENT),
            content = listOf(MessageContent.Text(text)),
        )

        fun agentFinished(caseId: UUID) =
            AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = agentName)

        /** An agent whose successive runs follow [runs], in order, each given the id of the case it runs in. */
        fun scriptedAgent(vararg runs: (UUID) -> Flow<CaseEvent>): Agent {
            val calls = AtomicInteger()
            return mockk {
                every { metadata } returns EntityMetadata(id = agentId)
                every { name } returns agentName
                every { id } returns agentId
                every { llmProvider } returns "test-provider"
                every { llmModel } returns "test-model"
                every { run(any<List<CaseEvent>>(), any()) } answers {
                    runs[calls.getAndIncrement()](firstArg<List<CaseEvent>>().first().caseId)
                }
            }
        }

        /** Shows activity every 100 ms for [durationMs], then answers [answer]. */
        fun busyRun(
            durationMs: Long,
            answer: String,
        ): (UUID) -> Flow<CaseEvent> =
            { caseId ->
                flow {
                    repeat((durationMs / 100).toInt()) {
                        delay(100)
                        emit(ThinkingEvent(namespaceId = namespaceId, caseId = caseId))
                    }
                    emit(agentAnswer(caseId, answer))
                    emit(agentFinished(caseId))
                }
            }

        fun delegationTool(
            service: CaseServiceImpl,
            events: CaseEventService,
            parentCaseId: UUID,
            timeoutMs: Long,
        ) = DelegationTool(
            subCaseManager = service,
            parentCaseId = parentCaseId,
            namespaceId = namespaceId,
            allowedAgents = listOf(agentName),
            loadCaseEvents = { events.findByParent(it) },
            timeoutMs = timeoutMs,
        )

        fun delegateTo(subCaseId: UUID? = null) = DelegationTool.Args(listOf(DelegationTool.Delegation(agentName, "work", subCaseId)))

        val delegationContext = ToolContext(namespaceId, userId, null, emptyList(), toolRequestId = "delegate-request")

        "a delegation outlives its timeout while the sub-case shows activity, and returns its answer" {
            runTest {
                // The sub-agent works for three times the delegation timeout, showing activity every 100 ms.
                val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val service =
                    buildService(
                        agent = scriptedAgent(busyRun(durationMs = 1_500, answer = "done")),
                        caseEventService = events,
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val parent = service.create(Case(namespaceId = namespaceId))

                    val tool = delegationTool(service, events, parent.id, timeoutMs = 500)

                    val result = tool.execute(delegateTo(), delegationContext)

                    val delegation = jacksonObjectMapper().readTree(result.output)[0]
                    delegation["success"].asBoolean() shouldBe true
                    delegation["result"].asText() shouldBe "done"
                } finally {
                    service.shutdown()
                }
            }
        }

        "a silent sub-case is stopped, not killed, when its delegation times out, and the parent can resume it" {
            runTest {
                val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                val service =
                    buildService(
                        agent =
                            scriptedAgent(
                                // First run: the sub-agent waits on a call that never answers.
                                { _ -> flow { awaitCancellation() } },
                                // Resumed run: it answers.
                                { caseId ->
                                    flow {
                                        emit(agentAnswer(caseId, "resumed"))
                                        emit(agentFinished(caseId))
                                    }
                                },
                            ),
                        caseEventService = events,
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val parent = service.create(Case(namespaceId = namespaceId))
                    val tool = delegationTool(service, events, parent.id, timeoutMs = 500)

                    val timedOutOutput = tool.execute(delegateTo(), delegationContext).output
                    val timedOut = jacksonObjectMapper().readTree(timedOutOutput)[0]

                    timedOut["errorType"].asText() shouldBe "TIMEOUT"
                    val subCaseId = UUID.fromString(timedOut["subCaseId"].asText())
                    service.getById(subCaseId).status shouldBe CaseStatus.IDLE
                    timedOut["error"].asText() shouldContain "subCaseId"

                    val resumedOutput = tool.execute(delegateTo(subCaseId), delegationContext).output
                    val resumed = jacksonObjectMapper().readTree(resumedOutput)[0]

                    resumed["success"].asBoolean() shouldBe true
                    resumed["result"].asText() shouldBe "resumed"
                } finally {
                    service.shutdown()
                }
            }
        }

        "recordActivity advances the activity of an active case and ignores an unknown one" {
            val service = buildService()
            try {
                val case = service.create(Case(namespaceId = namespaceId))
                val runtime = service.getCaseRuntime(case.id)
                val before = runtime.activityCount

                service.recordActivity(case.id)
                service.recordActivity(UUID.randomUUID())

                runtime.activityCount shouldBe before + 1
            } finally {
                service.shutdown()
            }
        }

        "activity in a nested delegation keeps the outer delegation waiting" {
            runTest {
                // Outer delegation → middle sub-case, which itself delegates → busy leaf sub-case. The middle
                // emits nothing while it waits: only the activity it relays keeps the outer delegation alive.
                val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
                lateinit var service: CaseServiceImpl
                val middleRun: (UUID) -> Flow<CaseEvent> = { caseId ->
                    flow {
                        val leafTool = delegationTool(service, events, caseId, timeoutMs = 2_000)
                        val leaf = leafTool.execute(delegateTo(), delegationContext)
                        val leafAnswer = jacksonObjectMapper().readTree(leaf.output)[0].path("result").asText()
                        emit(agentAnswer(caseId, "middle got: $leafAnswer"))
                        emit(agentFinished(caseId))
                    }
                }
                service =
                    buildService(
                        agent = scriptedAgent(middleRun, busyRun(durationMs = 6_000, answer = "leaf done")),
                        caseEventService = events,
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val parent = service.create(Case(namespaceId = namespaceId))

                    val tool = delegationTool(service, events, parent.id, timeoutMs = 3_000)

                    val result = tool.execute(delegateTo(), delegationContext)

                    val delegation = jacksonObjectMapper().readTree(result.output)[0]
                    delegation["success"].asBoolean() shouldBe true
                    delegation["result"].asText() shouldBe "middle got: leaf done"
                } finally {
                    service.shutdown()
                }
            }
        }

        // -------------------------------------------------------------------------
        // Rehydration: crash recovery from persisted AgentRunningEvent
        // -------------------------------------------------------------------------

        // -------------------------------------------------------------------------
        // Multi-line prompt resolution
        // -------------------------------------------------------------------------

        "multi-command prompt resolution executes each command as a separate sequential agent turn" {
            // Override the default promptService mock to return a real prompt with 3 content lines
            val multiPromptService =
                mockk<PromptService>(relaxed = true) {
                    every { findEffective(any(), any()) } returns
                        listOf(
                            Prompt(
                                metadata = EntityMetadata(),
                                name = "multi-prompt",
                                content = listOf("resolved-1", "resolved-2", "resolved-3"),
                            ),
                        )
                }

            var runCallCount = 0
            val countingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        runCallCount++
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }

            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns countingAgent
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    CaseEventServiceImpl(InMemoryCaseEventRepository()),
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = multiPromptService,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )

            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val idleCount =
                java.util.concurrent.atomic
                    .AtomicInteger(0)
            val awaiter =
                scope.launch {
                    withTimeout(8_000) {
                        runtime.events
                            .filterIsInstance<CaseStatusEvent>()
                            .first { event ->
                                when {
                                    event.status == CaseStatus.ERROR -> true
                                    event.status == CaseStatus.IDLE -> idleCount.incrementAndGet() >= 3
                                    else -> false
                                }
                            }
                    }
                }
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("/multi-prompt")),
            )
            awaiter.join()

            runCallCount shouldBe 3
            service.getById(case.id).status shouldBe CaseStatus.IDLE
        }

        // -------------------------------------------------------------------------
        // Prompt resolution failure: case must still reach IDLE
        // -------------------------------------------------------------------------

        "PromptResolutionException emits WarnEvent and case reaches IDLE" {
            // Regression test for the missing scope.launch { runtime.run() } in the
            // PromptResolutionException catch block.
            //
            // Before the fix, addMessage() caught the exception, called addUserMessage()
            // (which stored MessageEvent + AgentSelectedEvent), emitted a WarnEvent,
            // then returned without launching run(). The runtime had a pending
            // AgentSelectedEvent in its history but no one ever called run(), so the
            // case stayed in PENDING status forever — it never transitioned to IDLE.
            //
            // After the fix, run() is launched even when prompt resolution fails,
            // and the runtime processes the AgentSelectedEvent normally.

            val throwingPromptService =
                mockk<PromptService>(relaxed = true) {
                    every { findEffective(any(), any()) } throws
                        PromptResolutionException("cycle detected")
                }

            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns finishingAgent()
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    InMemoryCaseRepository(),
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = throwingPromptService,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )

            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("/some-prompt")),
            )
            awaiter.join()

            // The case must reach IDLE — not stay blocked in PENDING
            service.getById(case.id).status shouldBe CaseStatus.IDLE
            // A WarnEvent must have been persisted describing the resolution failure
            val persistedEvents = caseEventService.findByParent(case.id)
            persistedEvents.filterIsInstance<WarnEvent>() shouldHaveAtLeastSize 1
            persistedEvents
                .filterIsInstance<WarnEvent>()
                .any { it.message.contains("Prompt resolution failed") } shouldBe true
        }

        // -------------------------------------------------------------------------
        // UsageRecord emission
        // -------------------------------------------------------------------------

        "usage disabled runs with explicit cost thresholds without accessing accounting services" {
            val usageRecordService =
                mockk<UsageRecordService> {
                    every { create(any()) } throws IllegalStateException("analytics unavailable")
                }
            val runCostService =
                mockk<RunCostService> {
                    every { register(any(), any()) } throws IllegalStateException("cost analytics unavailable")
                }
            val nsService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns
                        Namespace(
                            metadata = EntityMetadata(id = namespaceId),
                            name = "test-namespace",
                            defaultAgentName = agentName,
                            runCostThreshold = 0.002,
                        )
                }
            var resolvedContext: AgentExecutionContext? = null
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } answers {
                        resolvedContext = secondArg<AgentExecutionContext>()
                        finishingAgent()
                    }
                }
            val eventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = eventService,
                    userService =
                        mockk {
                            every { findById(userId) } returns activeUser
                            every { getById(userId) } returns activeUser
                        },
                    namespaceService = nsService,
                    caseConfig = CaseConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    limitsConfig = LimitsConfigProperties(runCostThreshold = 0.001),
                    usageRecordService = usageRecordService,
                    runCostService = runCostService,
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            try {
                val case = service.create(Case(namespaceId = namespaceId, runCostThreshold = 0.003))
                val runtime = service.getCaseRuntime(case.id)
                val awaiter =
                    CoroutineScope(Dispatchers.IO).expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
                awaitSubscribers(runtime)
                service.addMessage(case.id, userActor, listOf(MessageContent.Text("hello")))
                awaiter.join()

                service.getById(case.id).status shouldBe CaseStatus.IDLE
                resolvedContext.shouldNotBeNull().usageAccumulator.shouldBeNull()
                val finished = eventService.findByParent(case.id).filterIsInstance<AgentFinishedEvent>().single()
                finished.llmUsage.shouldBeNull()
                finished.contextTokens.shouldBeNull()
                finished.contextWindow.shouldBeNull()
                service.isCostPaused(case.id) shouldBe false
                service.interruptCase(case.id)
            } finally {
                service.shutdown()
            }
            verify { usageRecordService wasNot Called }
            verify { runCostService wasNot Called }
        }

        "nominal run with LLM usage produces a UsageRecord with outcome COMPLETED" {
            // Verifies the full happy-path: the agentService injects LLM usage into the
            // accumulator via the context, and the finally block writes a COMPLETED record.
            val usageRepo = InMemoryUsageRecordRepository()
            val llmUsage =
                LlmUsage(
                    inputTokens = 100L,
                    outputTokens = 200L,
                    totalTokens = 300L,
                    estimatedCostUsd = 0.042,
                )
            // Capture the AgentExecutionContext to inject usage into the accumulator.
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val nsService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every {
                        resolveRunCostThreshold(namespaceId)
                    } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } answers {
                        val ctx = secondArg<AgentExecutionContext>()
                        ctx.usageAccumulator.shouldNotBeNull().record(llmUsage)
                        finishingAgent()
                    }
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
                    userService = userService,
                    namespaceService = nsService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(usageRepo),
                    usageConfig = UsageConfigProperties(enabled = true),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            val records = usageRepo.findAll()
            records.size shouldBe 1
            records[0].outcome shouldBe UsageOutcome.COMPLETED
            records[0].caseId shouldBe case.id
            records[0].namespaceId shouldBe namespaceId
            records[0].agentName shouldBe agentName
            records[0].inputTokens shouldBe 100L
            records[0].totalTokens shouldBe 300L
            records[0].cost shouldBe 0.042
        }

        "the finished event carries the context of the last LLM call and the window of its model" {
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val nsService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } answers {
                        val accumulator = secondArg<AgentExecutionContext>().usageAccumulator.shouldNotBeNull()
                        accumulator.record(
                            LlmUsage(inputTokens = 1_000, outputTokens = 100, totalTokens = 1_100),
                            200_000L,
                        )
                        accumulator.record(
                            LlmUsage(
                                inputTokens = 200,
                                cacheReadTokens = 41_000,
                                cacheWriteTokens = 500,
                                outputTokens = 300,
                                totalTokens = 42_000,
                            ),
                            200_000L,
                        )
                        finishingAgent()
                    }
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val eventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = eventService,
                    userService = userService,
                    namespaceService = nsService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    usageConfig = UsageConfigProperties(enabled = true),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            val finished = eventService.findByParent(case.id).filterIsInstance<AgentFinishedEvent>().single()
            finished.llmUsage.shouldNotBeNull().totalTokens shouldBe 43_100L
            finished.contextTokens shouldBe 42_000L
            finished.contextWindow shouldBe 200_000L
        }

        "run without any LLM calls produces no UsageRecord" {
            // Critical invariant: a run that makes no LLM calls must not produce a
            // zero-cost record that would pollute aggregations.
            val usageRepo = InMemoryUsageRecordRepository()
            val service =
                buildService(usageRecordRepository = usageRepo, usageConfig = UsageConfigProperties(enabled = true))
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            // The mock agent does not call the LLM — hasData is false, no record written.
            usageRepo.findAll() shouldBe emptyList()
        }

        "agent recording LlmUsage.ZERO produces no UsageRecord" {
            // Regression for the CostCalculator.extract() returning LlmUsage.ZERO path.
            // Before the UsageAccumulator guard, record(ZERO) would transition costRef
            // from UNSET to null, making hasData=true and causing a zero-token record
            // to be written — polluting aggregations.
            val usageRepo = InMemoryUsageRecordRepository()
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val nsService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every {
                        resolveRunCostThreshold(namespaceId)
                    } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } answers {
                        val ctx = secondArg<AgentExecutionContext>()
                        // Simulate CostCalculator returning ZERO (provider returned no usage metadata)
                        ctx.usageAccumulator.shouldNotBeNull().record(LlmUsage.ZERO)
                        finishingAgent()
                    }
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
                    userService = userService,
                    namespaceService = nsService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(usageRepo),
                    usageConfig = UsageConfigProperties(enabled = true),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            service.getById(case.id).status shouldBe CaseStatus.IDLE
            // record(ZERO) must not set hasData — no record should be written.
            usageRepo.findAll() shouldBe emptyList()
        }

        "UsageRecord write failure does not affect the run outcome" {
            // Critical invariant: observability must never bring down the domain.
            // If usageRecordService.create throws, the case must still reach IDLE.
            // We inject LLM usage so hasData=true, then make the service throw.
            val llmUsage = LlmUsage(totalTokens = 50L, estimatedCostUsd = 0.001)
            val failingUsageRecordService =
                mockk<UsageRecordService> {
                    every { create(any()) } throws RuntimeException("Neo4j unavailable")
                }
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val nsService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every {
                        resolveRunCostThreshold(namespaceId)
                    } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } answers {
                        val ctx = secondArg<AgentExecutionContext>()
                        ctx.usageAccumulator.shouldNotBeNull().record(llmUsage)
                        finishingAgent()
                    }
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val throwingService =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
                    userService = userService,
                    namespaceService = nsService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = failingUsageRecordService,
                    usageConfig = UsageConfigProperties(enabled = true),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = throwingService.create(Case(namespaceId = namespaceId))
            val runtime = throwingService.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            throwingService.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            // The case must reach IDLE despite the usage record write failing.
            throwingService.getById(case.id).status shouldBe CaseStatus.IDLE
        }

        // -------------------------------------------------------------------------
        // Stop / Kill of a turn whose agent is suspended (LLM call, tool)
        // -------------------------------------------------------------------------

        /** An agent that hangs in a suspended call until its run is cancelled. */
        fun hangingAgent(
            started: CompletableDeferred<Unit>,
            cancelled: CompletableDeferred<Unit>,
        ): Agent =
            mockk<Agent> {
                every { metadata } returns EntityMetadata(id = agentId)
                every { name } returns agentName
                every { id } returns agentId
                every { llmProvider } returns "test-provider"
                every { llmModel } returns "test-model"
                every { run(any<List<CaseEvent>>(), any()) } answers {
                    flow<CaseEvent> {
                        started.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            cancelled.complete(Unit)
                        }
                    }
                }
            }

        suspend fun awaitStatus(
            service: CaseServiceImpl,
            caseId: UUID,
            status: CaseStatus,
        ) = withTimeout(3_000) { while (service.getById(caseId).status != status) delay(10) }

        "interruptCase cancels a running agent turn and ends the case IDLE" {
            runTest {
                // A Stop no longer waits for the agent to return from its tool or LLM call.
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                val service =
                    buildService(
                        agent = hangingAgent(started, cancelled),
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val case = service.create(Case(namespaceId = namespaceId))
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("long task")))
                    withTimeout(3_000) { started.await() }

                    service.interruptCase(case.id)

                    withTimeout(3_000) { cancelled.await() }
                    awaitStatus(service, case.id, CaseStatus.IDLE)
                    // IDLE is published just before run() releases the runtime.
                    val runtime = service.findActiveRuntime(case.id).shouldNotBeNull()
                    withTimeout(3_000) { while (runtime.isRunning()) delay(10) }
                } finally {
                    service.shutdown()
                }
            }
        }

        "interruptCase cancels a running agent turn admitted by a launch gate" {
            runTest {
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                val gate = TestLaunchGate().apply { open = true }
                val service =
                    buildService(
                        agent = hangingAgent(started, cancelled),
                        caseLaunchGate = gate,
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val case = service.create(Case(namespaceId = namespaceId))
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("long task")))
                    withTimeout(3_000) { started.await() }

                    service.interruptCase(case.id)

                    withTimeout(3_000) { cancelled.await() }
                    awaitStatus(service, case.id, CaseStatus.IDLE)
                } finally {
                    service.shutdown()
                }
            }
        }

        "interruptCase cancels the running turns of the parent and its sub-cases" {
            runTest {
                val started =
                    java.util.concurrent.atomic
                        .AtomicInteger()
                val cancelled =
                    java.util.concurrent.atomic
                        .AtomicInteger()
                val agent =
                    mockk<Agent> {
                        every { metadata } returns EntityMetadata(id = agentId)
                        every { name } returns agentName
                        every { id } returns agentId
                        every { llmProvider } returns "test-provider"
                        every { llmModel } returns "test-model"
                        every { run(any<List<CaseEvent>>(), any()) } answers {
                            flow<CaseEvent> {
                                started.incrementAndGet()
                                try {
                                    awaitCancellation()
                                } finally {
                                    cancelled.incrementAndGet()
                                }
                            }
                        }
                    }
                val service = buildService(agent = agent, coroutineContext = StandardTestDispatcher(testScheduler))
                try {
                    val parent = service.create(Case(namespaceId = namespaceId))
                    val child = service.create(Case(namespaceId = namespaceId, parentCaseId = parent.id))
                    service.addMessage(parent.id, userActor, listOf(MessageContent.Text("delegate")))
                    service.addMessage(child.id, userActor, listOf(MessageContent.Text("sub-task")))
                    withTimeout(3_000) { while (started.get() < 2) delay(10) }

                    service.interruptCase(parent.id)

                    withTimeout(3_000) { while (cancelled.get() < 2) delay(10) }
                    awaitStatus(service, parent.id, CaseStatus.IDLE)
                    awaitStatus(service, child.id, CaseStatus.IDLE)
                } finally {
                    service.shutdown()
                }
            }
        }

        "a stopped agent run records its usage as INTERRUPTED, not FAILED" {
            runTest {
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                val usageRepo = InMemoryUsageRecordRepository()
                val agent = hangingAgent(started, cancelled)
                val agentService =
                    mockk<AgentService> {
                        every { resolveAgentName(any(), any(), any()) } returns agentName
                        // The LLM was called before the Stop: the accumulator has data to record.
                        coEvery { findAgentByName(agentName, any(), any()) } answers {
                            secondArg<AgentExecutionContext>()
                                .usageAccumulator
                                .shouldNotBeNull()
                                .record(LlmUsage(totalTokens = 80L, estimatedCostUsd = 0.002))
                            agent
                        }
                    }
                val service =
                    buildService(
                        agent = agent,
                        usageRecordRepository = usageRepo,
                        usageConfig = UsageConfigProperties(enabled = true),
                        agentService = agentService,
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val case = service.create(Case(namespaceId = namespaceId))
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("long task")))
                    withTimeout(3_000) { started.await() }

                    service.interruptCase(case.id)

                    awaitStatus(service, case.id, CaseStatus.IDLE)
                    withTimeout(3_000) { while (usageRepo.findAll().isEmpty()) delay(10) }
                    usageRepo.findAll().single().outcome shouldBe UsageOutcome.INTERRUPTED
                } finally {
                    service.shutdown()
                }
            }
        }

        "killCase cancels a running agent turn and ends the case KILLED" {
            runTest {
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                val service =
                    buildService(
                        agent = hangingAgent(started, cancelled),
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val case = service.create(Case(namespaceId = namespaceId))
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("long task")))
                    withTimeout(3_000) { started.await() }

                    service.killCase(case.id)

                    withTimeout(3_000) { cancelled.await() }
                    awaitStatus(service, case.id, CaseStatus.KILLED)
                } finally {
                    service.shutdown()
                }
            }
        }

        "a killed agent run records its usage as INTERRUPTED, not FAILED" {
            runTest {
                val started = CompletableDeferred<Unit>()
                val cancelled = CompletableDeferred<Unit>()
                val usageRepo = InMemoryUsageRecordRepository()
                val agent = hangingAgent(started, cancelled)
                val agentService =
                    mockk<AgentService> {
                        every { resolveAgentName(any(), any(), any()) } returns agentName
                        // The LLM was called before the Kill: the accumulator has data to record.
                        coEvery { findAgentByName(agentName, any(), any()) } answers {
                            secondArg<AgentExecutionContext>()
                                .usageAccumulator
                                .shouldNotBeNull()
                                .record(LlmUsage(totalTokens = 80L, estimatedCostUsd = 0.002))
                            agent
                        }
                    }
                val service =
                    buildService(
                        agent = agent,
                        usageRecordRepository = usageRepo,
                        usageConfig = UsageConfigProperties(enabled = true),
                        agentService = agentService,
                        coroutineContext = StandardTestDispatcher(testScheduler),
                    )
                try {
                    val case = service.create(Case(namespaceId = namespaceId))
                    service.addMessage(case.id, userActor, listOf(MessageContent.Text("long task")))
                    withTimeout(3_000) { started.await() }

                    service.killCase(case.id)

                    awaitStatus(service, case.id, CaseStatus.KILLED)
                    withTimeout(3_000) { while (usageRepo.findAll().isEmpty()) delay(10) }
                    usageRepo.findAll().single().outcome shouldBe UsageOutcome.INTERRUPTED
                } finally {
                    service.shutdown()
                }
            }
        }

        "agent flow error still produces a UsageRecord with outcome FAILED" {
            // When the agent flow throws, the .catch block sets outcome=FAILED.
            // If the accumulator has data (LLM was called before the error),
            // the finally block must write a FAILED record.
            val usageRepo = InMemoryUsageRecordRepository()
            val llmUsage = LlmUsage(totalTokens = 80L, estimatedCostUsd = 0.002)
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val nsService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every {
                        resolveRunCostThreshold(namespaceId)
                    } returns null
                }
            val throwingAgent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { id } returns agentId
                    every { llmProvider } returns "anthropic"
                    every { llmModel } returns "claude-sonnet"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        flow<CaseEvent> { throw RuntimeException("simulated LLM error") }
                    }
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } answers {
                        val ctx = secondArg<AgentExecutionContext>()
                        // Simulate: LLM was called before the error, accumulator has data.
                        ctx.usageAccumulator.shouldNotBeNull().record(llmUsage)
                        throwingAgent
                    }
                }
            val userService =
                mockk<UserService> {
                    every { findById(userId) } returns activeUser
                    every { getById(userId) } returns activeUser
                }
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository()),
                    userService = userService,
                    namespaceService = nsService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(usageRepo),
                    usageConfig = UsageConfigProperties(enabled = true),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )
            val case = service.create(Case(namespaceId = namespaceId))
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)
            service.addMessage(
                caseId = case.id,
                actor = userActor,
                content = listOf(MessageContent.Text("hello")),
            )
            awaiter.join()

            // Case reaches IDLE — the .catch in the flow swallowed the error.
            service.getById(case.id).status shouldBe CaseStatus.IDLE
            // A record must have been written with outcome=FAILED.
            val records = usageRepo.findAll()
            records.size shouldBe 1
            records[0].outcome shouldBe UsageOutcome.FAILED
            records[0].totalTokens shouldBe 80L
        }

        // -------------------------------------------------------------------------
        // edit: a user edit lands on the fresh case when a concurrent write wins
        // -------------------------------------------------------------------------

        "edit applies the change again to a case written concurrently, keeping that write" {
            val repository = spyk(InMemoryCaseRepository())
            val service = buildService(caseRepository = repository)
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "draft"))
                var raced = false
                every { repository.save(match { it.title == "renamed" }) } answers {
                    if (raced) {
                        callOriginal()
                    } else {
                        raced = true
                        // A status change commits between the edit's read and its save, which is refused.
                        repository.save(service.getById(case.id).copy(status = CaseStatus.RUNNING))
                        throw OptimisticLockingFailureException("stale")
                    }
                }

                service.edit(case.id) { it.copy(title = "renamed") }

                val saved = service.getById(case.id)
                saved.title shouldBe "renamed"
                saved.status shouldBe CaseStatus.RUNNING
            } finally {
                service.shutdown()
            }
        }

        "edit answers 409 once concurrent writes have won every attempt" {
            val repository = spyk(InMemoryCaseRepository())
            val service = buildService(caseRepository = repository)
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "draft"))
                every { repository.save(match { it.title == "renamed" }) } throws
                    OptimisticLockingFailureException("stale")

                shouldThrow<ConflictException> { service.edit(case.id) { it.copy(title = "renamed") } }

                verify(exactly = CHANGE_ATTEMPTS) { repository.save(match { it.title == "renamed" }) }
                service.getById(case.id).title shouldBe "draft"
            } finally {
                service.shutdown()
            }
        }

        "edit keeps the status and namespace a change tries to set" {
            val service = buildService()
            try {
                val case = service.create(Case(namespaceId = namespaceId, title = "draft"))

                val saved =
                    service.edit(case.id) {
                        it.copy(title = "renamed", status = CaseStatus.RUNNING, namespaceId = UUID.randomUUID())
                    }

                saved.title shouldBe "renamed"
                saved.status shouldBe case.status
                saved.namespaceId shouldBe namespaceId
            } finally {
                service.shutdown()
            }
        }

        "edit of an unknown or deleted case is a 404" {
            val service = buildService()
            try {
                val deleted = service.create(Case(namespaceId = namespaceId, title = "gone"))
                service.delete(deleted.id)

                shouldThrow<ResourceNotFoundException> { service.edit(UUID.randomUUID()) { it.copy(title = "x") } }
                shouldThrow<ResourceNotFoundException> { service.edit(deleted.id) { it.copy(title = "x") } }
            } finally {
                service.shutdown()
            }
        }

        // -------------------------------------------------------------------------
        // resumeSubCase: security — ownership and namespace checks
        // -------------------------------------------------------------------------

        "resumeSubCase rejects a sub-case that belongs to a different parent" {
            // Confused-deputy scenario: an agent obtains a subCaseId that belongs to
            // another parent and tries to inject a message into it.
            val service = buildService()

            val legitimateParent = service.create(Case(namespaceId = namespaceId))
            val attackingParent = service.create(Case(namespaceId = namespaceId))

            // Sub-case is a child of legitimateParent, not attackingParent
            val subCase =
                service.create(
                    Case(namespaceId = namespaceId, parentCaseId = legitimateParent.id, status = CaseStatus.IDLE),
                )

            shouldThrow<IllegalStateException> {
                service.resumeSubCase(
                    subCaseId = subCase.id,
                    parentCaseId = attackingParent.id, // wrong parent
                    agentName = agentName,
                    task = "injected task",
                    userId = userId,
                    allowedAgents = listOf(agentName),
                )
            }
        }

        "resumeSubCase rejects a sub-case from a different namespace" {
            // Cross-tenant scenario: a sub-case exists in namespaceId but the parent
            // case lives in a different namespace. The check must reject this even
            // though the parentCaseId relationship is correctly set.
            val otherNamespaceId = UUID.randomUUID()

            // Build a service that also knows about the second namespace
            val otherNamespace =
                Namespace(
                    metadata = EntityMetadata(id = otherNamespaceId),
                    name = "other-namespace",
                    defaultAgentName = agentName,
                )
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val dualNamespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { findById(otherNamespaceId) } returns otherNamespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                    every { resolveRunCostThreshold(otherNamespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns finishingAgent()
                }
            val caseRepository = InMemoryCaseRepository()
            val caseEventService = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val service =
                CaseServiceImpl(
                    agentService = agentService,
                    agentConfigService = allowAllAgentConfigService,
                    agentConfigProperties = AgentConfigProperties(agentName = agentName),
                    caseRepository = caseRepository,
                    caseEventService = caseEventService,
                    userService =
                        mockk {
                            every { findById(userId) } returns activeUser
                            every { getById(userId) } returns activeUser
                        },
                    namespaceService = dualNamespaceService,
                    caseConfig = CaseConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    limitsConfig = LimitsConfigProperties(),
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )

            // Parent lives in namespaceId
            val parentCase = service.create(Case(namespaceId = namespaceId))
            // Sub-case lives in otherNamespaceId but has parentCaseId pointing to parentCase
            // (simulates a namespace field that was tampered with). create() rejects a
            // cross-namespace parent, so the row is written straight to the repository.
            val foreignSubCase =
                caseRepository.save(
                    Case(namespaceId = otherNamespaceId, parentCaseId = parentCase.id, status = CaseStatus.IDLE),
                )

            shouldThrow<IllegalStateException> {
                service.resumeSubCase(
                    subCaseId = foreignSubCase.id,
                    parentCaseId = parentCase.id,
                    agentName = agentName,
                    task = "cross-tenant injection",
                    userId = userId,
                    allowedAgents = listOf(agentName),
                )
            }
        }

        "resumeSubCase rejects a top-level case (parentCaseId is null)" {
            // A top-level case has no parent. Passing any parentCaseId must be rejected
            // because the ownership check (subCase.parentCaseId == parentCaseId) will
            // never hold when subCase.parentCaseId is null.
            val service = buildService()

            val parentCase = service.create(Case(namespaceId = namespaceId))
            val topLevelCase = service.create(Case(namespaceId = namespaceId, status = CaseStatus.IDLE))
            // topLevelCase.parentCaseId is null — it is not a sub-case of anything

            shouldThrow<IllegalStateException> {
                service.resumeSubCase(
                    subCaseId = topLevelCase.id,
                    parentCaseId = parentCase.id, // parentCase is unrelated
                    agentName = agentName,
                    task = "trying to resume a top-level case",
                    userId = userId,
                    allowedAgents = listOf(agentName),
                )
            }
        }

        "resumeSubCase succeeds for a legitimate parent resuming its own IDLE sub-case" {
            // Non-regression: the happy path must still work after adding the new checks.
            val service = buildService()

            val parentCase = service.create(Case(namespaceId = namespaceId))
            // Create the sub-case directly in IDLE status to skip a full agent run
            val subCase =
                service.create(
                    Case(namespaceId = namespaceId, parentCaseId = parentCase.id, status = CaseStatus.IDLE),
                )

            // resumeSubCase must not throw and must return a live runtime
            val runtime =
                service.resumeSubCase(
                    subCaseId = subCase.id,
                    parentCaseId = parentCase.id,
                    agentName = agentName,
                    task = "legitimate follow-up",
                    userId = userId,
                    allowedAgents = listOf(agentName),
                )

            runtime.id shouldBe subCase.id
        }

        "resumeSubCase marks the resumed turn queued until it starts, instead of leaving it IDLE" {
            runTest {
                // Without a launch gate the turn starts asynchronously: a delegation waiting on the sub-case
                // must not read the IDLE left by its previous turn as the end of the resumed one.
                val service = buildService(coroutineContext = StandardTestDispatcher(testScheduler))
                try {
                    val parent = service.create(Case(namespaceId = namespaceId))
                    val subCase =
                        service.create(
                            Case(namespaceId = namespaceId, parentCaseId = parent.id, status = CaseStatus.IDLE),
                        )

                    val runtime =
                        service.resumeSubCase(subCase.id, parent.id, agentName, "more work", userId, listOf(agentName))

                    runtime.statusFlow.value shouldBe CaseStatus.PENDING
                    testScheduler.advanceUntilIdle()
                    runtime.statusFlow.value shouldBe CaseStatus.IDLE
                } finally {
                    service.shutdown()
                }
            }
        }

        "resumeSubCase refuses a sub-case whose previous turn has not released it yet" {
            // The previous turn persists IDLE, then records its status event before it releases the runtime: a
            // turn launched in between would be skipped, and the delegation would return the previous answer.
            val idleEventReached = CountDownLatch(1)
            val releaseIdleEvent = CountDownLatch(1)
            val holdOnce = AtomicBoolean(true)
            val events = spyk(CaseEventServiceImpl(InMemoryCaseEventRepository()))
            every { events.create(match { it is CaseStatusEvent && it.status == CaseStatus.IDLE }) } answers {
                if (holdOnce.compareAndSet(true, false)) {
                    idleEventReached.countDown()
                    releaseIdleEvent.await(5, TimeUnit.SECONDS)
                }
                callOriginal()
            }
            val answering = { text: String ->
                { caseId: UUID ->
                    flow {
                        emit(agentAnswer(caseId, text))
                        emit(agentFinished(caseId))
                    }
                }
            }
            val service =
                buildService(agent = scriptedAgent(answering("first"), answering("second")), caseEventService = events)
            try {
                val parent = service.create(Case(namespaceId = namespaceId))
                val tool = delegationTool(service, events, parent.id, timeoutMs = 5_000)
                val first = jacksonObjectMapper().readTree(tool.execute(delegateTo(), delegationContext).output)[0]
                val subCaseId = UUID.fromString(first["subCaseId"].asText())
                idleEventReached.await(5, TimeUnit.SECONDS) shouldBe true

                val refusedOutput = tool.execute(delegateTo(subCaseId), delegationContext).output
                val refused = jacksonObjectMapper().readTree(refusedOutput)[0]

                refused["success"].asBoolean() shouldBe false
                refused["error"].asText() shouldContain "previous turn"
                releaseIdleEvent.countDown()
                val runtime = service.getCaseRuntime(subCaseId)
                withTimeout(5_000) { while (runtime.isRunning()) delay(10) }
                val resumedOutput = tool.execute(delegateTo(subCaseId), delegationContext).output
                jacksonObjectMapper().readTree(resumedOutput)[0]["result"].asText() shouldBe "second"
            } finally {
                releaseIdleEvent.countDown()
                service.shutdown()
            }
        }

        "rehydrated case with AgentRunningEvent as last event runs agent exactly once and reaches IDLE" {
            // Regression: when a case is rehydrated from persistence after a crash,
            // the last persisted event may be an AgentRunningEvent (emitted by runAgent
            // before agent.run()). processNextStep finds it and calls runAgent, which
            // now emits ANOTHER AgentRunningEvent. After the agent finishes, the second
            // AgentRunningEvent could be found by the next processNextStep iteration
            // (it's newer than AgentFinishedEvent), causing an infinite loop.
            //
            // Expected: the agent runs exactly once, no infinite loop, case reaches IDLE.

            var runCallCount = 0
            val countingAgent =
                mockk<Agent> {
                    every { id } returns agentId
                    every { metadata } returns EntityMetadata(id = agentId)
                    every { name } returns agentName
                    every { llmProvider } returns "test-provider"
                    every { llmModel } returns "test-model"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        runCallCount++
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = agentId,
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }

            // Build the service with a pre-existing case that has events simulating a crash
            // after AgentRunningEvent was emitted but before AgentFinishedEvent.
            val caseEventRepo = InMemoryCaseEventRepository()
            val caseEventService = CaseEventServiceImpl(caseEventRepo)
            val caseRepository = InMemoryCaseRepository()
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "test-namespace",
                    defaultAgentName = agentName,
                )
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(namespaceId) } returns null
                }
            val agentService =
                mockk<AgentService> {
                    every { resolveAgentName(any(), any(), any()) } returns agentName
                    coEvery { findAgentByName(agentName, any(), any()) } returns countingAgent
                }
            val userService = mockk<UserService> { every { findById(userId) } returns activeUser }
            val service =
                CaseServiceImpl(
                    agentService,
                    allowAllAgentConfigService,
                    AgentConfigProperties(),
                    caseRepository,
                    caseEventService,
                    userService,
                    namespaceService,
                    caseConfig = CaseConfigProperties(),
                    limitsConfig = LimitsConfigProperties(),
                    permissionService = permissionService,
                    promptService = promptServiceMock,
                    caseNamingService = noOpCaseNamingService,
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = caseListUpdateBroadcaster,
                )

            // Insert the case directly into the repository so no runtime is created in
            // activeRuntimes. The subsequent getCaseRuntime() call will then trigger
            // rehydrate(), which loads the pre-populated events from the event store
            // and passes them as inputEvents to buildRuntime().
            val case = Case(namespaceId = namespaceId, status = CaseStatus.RUNNING)
            caseRepository.save(case)

            // Pre-populate events as if the case crashed after AgentRunningEvent
            val existingMessage =
                MessageEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    actor = userActor,
                    content = listOf(MessageContent.Text("hello")),
                )
            val existingSelected =
                AgentSelectedEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    agentId = agentId,
                    agentName = agentName,
                )
            val existingRunning =
                AgentRunningEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    agentId = agentId,
                    agentName = agentName,
                    llmProvider = "test-provider",
                    llmModel = "test-model",
                )
            caseEventService.create(existingMessage)
            caseEventService.create(existingSelected)
            caseEventService.create(existingRunning)

            // Rehydrate: getCaseRuntime loads past events from the event store
            val runtime = service.getCaseRuntime(case.id)
            val scope = CoroutineScope(Dispatchers.IO)

            val awaiter = scope.expectCaseStatus(runtime, CaseStatus.IDLE, CaseStatus.ERROR)
            awaitSubscribers(runtime)

            // Trigger the run loop — no new message, just resume from persisted state
            runtime.run()

            awaiter.join()

            runCallCount shouldBe 1
            service.getById(case.id).status shouldBe CaseStatus.IDLE
        }
    })
