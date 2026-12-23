package io.whozoss.agentos.caseFlow

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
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
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.util.UUID

/**
 * How [CaseServiceImpl] treats a naming coroutine that fails: a failure is logged as an error (class only, see
 * `errorSafe`), but a cancellation
 * (service shutdown) is propagated, never logged as a failure, and does not stop the next turns of the case.
 */
class CaseServiceNamingTriggerSpec :
    StringSpec({
        timeout = 30_000

        "a cancellation of the naming coroutine is not logged as a failure and the case keeps running" {
            val fixture = NamingTriggerFixture(CancellationException("service shutting down"))
            try {
                fixture.sendAndAwaitIdle()
                coVerify(atLeast = 1, timeout = 5_000) { fixture.namingService.nameCase(any(), any(), any()) }
                delay(300)

                fixture.namingErrors().shouldBeEmpty()

                // The service scope survived: another message still runs to IDLE.
                fixture.sendAndAwaitIdle()
            } finally {
                fixture.close()
            }
        }

        "a failure of the naming coroutine is still logged as an error" {
            val fixture = NamingTriggerFixture(RuntimeException("title model unavailable"))
            try {
                fixture.sendAndAwaitIdle()
                coVerify(atLeast = 1, timeout = 5_000) { fixture.namingService.nameCase(any(), any(), any()) }
                withTimeout(5_000) { while (fixture.namingErrors().isEmpty()) delay(10) }

                fixture.namingErrors().shouldNotBeEmpty()
                // Logged through errorSafe: the exception class above DEBUG, never its message nor the throwable.
                fixture.namingErrors().all { it.formattedMessage.contains("RuntimeException") } shouldBe true
                fixture.namingErrors().none { it.formattedMessage.contains("title model unavailable") } shouldBe true
                fixture.namingErrors().all { it.throwableProxy == null } shouldBe true
            } finally {
                fixture.close()
            }
        }
    })

/** Real [CaseServiceImpl] on in-memory stores, with a deterministic agent and a naming service that always fails. */
private class NamingTriggerFixture(
    namingFailure: Throwable,
) {
    private val namespaceId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val agentName = "naming-agent"
    private val agentId = UUID.randomUUID()
    private val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
    private val cases = InMemoryCaseRepository()
    val namingService: CaseNamingService =
        mockk(relaxed = true) {
            coEvery { nameCase(any(), any(), any()) } throws namingFailure
        }
    private val agents =
        mockk<AgentService> {
            every { resolveAgentName(any(), any(), any()) } returns agentName
            coEvery { findAgentByName(agentName, any(), any()) } answers {
                val context = secondArg<AgentExecutionContext>()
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
    private val user = User(metadata = EntityMetadata(id = userId), externalId = "naming-user", email = "naming@example.test")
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
                        Namespace(metadata = EntityMetadata(id = namespaceId), name = "naming", defaultAgentName = agentName)
                    every { resolveRunCostThreshold(namespaceId) } returns null
                },
            caseConfig = CaseConfigProperties(summaryEnabled = false),
            permissionService = mockk(relaxed = true),
            promptService = mockk(relaxed = true),
            caseNamingService = namingService,
            limitsConfig = LimitsConfigProperties(),
            usageRecordService = mockk(relaxed = true),
            usageConfig = UsageConfigProperties(enabled = false),
            caseListUpdateBroadcaster = mockk(relaxed = true),
        )

    private val case = service.create(Case(namespaceId = namespaceId))

    private val serviceLogger = LoggerFactory.getLogger(CaseServiceImpl::class.java) as Logger
    private val logs = ListAppender<ILoggingEvent>().also { it.start() }

    init {
        serviceLogger.addAppender(logs)
    }

    /** The `[CaseNaming] Failed` errors logged by the service so far. */
    fun namingErrors(): List<ILoggingEvent> =
        logs.list.toList().filter { it.level == Level.ERROR && it.formattedMessage.contains("[CaseNaming] Failed") }

    fun close() {
        serviceLogger.detachAppender(logs)
        logs.stop()
        service.shutdown()
    }

    suspend fun sendAndAwaitIdle() =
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
                case.id,
                Actor(userId.toString(), "Naming User", ActorRole.USER),
                listOf(MessageContent.Text("hello")),
            )
            val idleEvent = idle.await()
            // IDLE is published before run() lets go of the runtime: wait for the release before the next message.
            withTimeout(8_000) { while (runtime.isRunning()) delay(5) }
            idleEvent
        }
}
