package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.caseFlow.CaseNamingService
import io.whozoss.agentos.caseFlow.CaseServiceImpl
import io.whozoss.agentos.caseFlow.InMemoryCaseRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.scheduledPrompt.InMemoryScheduledPromptUserRunRepository
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.UUID

/**
 * What [LoopTestRunService] leaves behind, checked against the REAL [CaseServiceImpl] (in-memory storage): the unit
 * spec of the service mocks the case service, so it cannot tell whether the case it writes behaves like a normal one.
 *
 * A test run writes its events directly and puts the case back to IDLE through the live runtime. This spec checks
 * that the case really ends IDLE (in memory and in storage) and that the user can then send a follow-up message,
 * which runs an agent as in any other case. The search finds nothing, so no case is started.
 */
class LoopTestRunCaseLifecycleUnitSpec :
    StringSpec({
        val objectMapper = ObjectMapper().registerKotlinModule()
        val namespaceId = UUID.randomUUID()
        val agentConfigId = UUID.randomUUID()
        val loopAgentName = "LoopAgent"
        val helperName = "Helper"
        val loopUser = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "loop-user", email = "loop-user@example.com")

        val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
        val cases = InMemoryCaseRepository()

        val userService =
            mockk<UserService> {
                every { findById(loopUser.id) } returns loopUser
                every { getById(loopUser.id) } returns loopUser
            }
        val agentConfigService =
            mockk<AgentConfigService> {
                every { findById(agentConfigId) } returns
                    AgentConfig(
                        metadata = EntityMetadata(id = agentConfigId),
                        namespaceId = namespaceId,
                        name = loopAgentName,
                        executionMode = ExecutionMode.LOOP,
                        enabled = true,
                    )
                every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } returns
                    listOf(AgentConfig(namespaceId = namespaceId, name = helperName))
            }
        val namespaceService =
            mockk<NamespaceService> {
                every { findById(namespaceId) } returns Namespace(metadata = EntityMetadata(id = namespaceId), name = "test-namespace")
                every { resolveRunCostThreshold(any()) } returns null
            }

        // The loop agent: a search tool that finds nothing, and a start tool that is never called.
        val searchTool =
            mockk<StandardTool<*>> {
                every { name } returns "SearchItems"
                coEvery { executeWithJson(any(), any()) } returns
                    ToolExecutionResult(
                        output = "page",
                        success = true,
                        structuredOutput =
                            objectMapper.valueToTree(
                                mapOf("data" to emptyList<Any>(), "metadata" to mapOf("totalCount" to 0, "next" to null)),
                            ),
                    )
            }
        val starterTool = mockk<StandardTool<*>> { every { name } returns "FreeCaseStarterForUser" }
        val loopAgent =
            AgentLoop(
                metadata = EntityMetadata(id = agentConfigId),
                name = loopAgentName,
                objectMapper = objectMapper,
                runner = mockk<LoopWorkflowRunnerService>(),
                resolvedTools = listOf(searchTool, starterTool),
                triggerUser = loopUser,
            )

        // The agent that answers the follow-up message.
        val helper =
            object : Agent {
                override val metadata = EntityMetadata()
                override val name = helperName
                override val llmProvider = "test-provider"
                override val llmModel = "test-model"

                override fun run(
                    events: List<CaseEvent>,
                    shouldContinue: () -> Boolean,
                ): Flow<CaseEvent> =
                    flow {
                        emit(AgentFinishedEvent(namespaceId = namespaceId, caseId = events.first().caseId, agentId = id, agentName = name))
                    }
            }
        val agentService =
            mockk<AgentService> {
                every { resolveAgentName(any(), any(), any()) } answers { firstArg<String>() }
                coEvery { findAgentByName(loopAgentName, any(), any()) } returns loopAgent
                coEvery { findAgentByName(helperName, any(), any()) } returns helper
            }

        val caseService =
            CaseServiceImpl(
                agentService = agentService,
                agentConfigService = agentConfigService,
                agentConfigProperties = AgentConfigProperties(),
                caseRepository = cases,
                caseEventService = events,
                userService = userService,
                namespaceService = namespaceService,
                caseConfig = CaseConfigProperties(),
                limitsConfig = LimitsConfigProperties(),
                permissionService = mockk<PermissionService>(relaxed = true),
                promptService = mockk<PromptService>(relaxed = true),
                caseNamingService = mockk<CaseNamingService>(relaxed = true),
                usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                usageConfig = UsageConfigProperties(),
            )

        val testRunService =
            LoopTestRunService(
                objectMapper = objectMapper,
                userService = userService,
                limitsConfig = LimitsConfigProperties(),
                agentConfigService = agentConfigService,
                agentService = agentService,
                subCaseManager = mockk<SubCaseManager>(),
                userRunRepository = InMemoryScheduledPromptUserRunRepository { _, _ -> setOf(loopUser.id) },
                caseService = caseService,
                caseEventService = events,
                permissionService = mockk<PermissionService>(relaxed = true),
            )

        "the case of a test run ends IDLE, and accepts a follow-up message that runs an agent" {
            try {
                val result =
                    testRunService.run(
                        LoopTestRunRequest(
                            namespaceId = namespaceId,
                            callerUserId = loopUser.id,
                            agentConfigId = agentConfigId,
                            promptContent = "Review this item.",
                            flowConfiguration =
                                objectMapper.readTree(
                                    """{"search": {"tool": "SearchItems"}, "act": {"agentName": "Reporter"}}""",
                                ),
                            name = "Weekly report",
                        ),
                    )
                result.outcome.shouldBeInstanceOf<LoopRunOutcome.Completed>()
                val caseId = result.caseId

                // IDLE, in memory (the live runtime) and in storage
                caseService.getCaseRuntime(caseId).statusFlow.value shouldBe CaseStatus.IDLE
                caseService.getById(caseId).status shouldBe CaseStatus.IDLE
                events.findByParent(caseId).filterIsInstance<AgentFinishedEvent>() shouldHaveSize 1

                // Events are ordered by timestamp: a message must come after the last event of the run. The run may
                // end within the same millisecond as its last event, so wait for the clock to move past it.
                val lastEventAt = events.findByParent(caseId).maxOf { it.timestamp }
                while (!Instant.now().isAfter(lastEventAt)) delay(1)

                // A follow-up message runs the agent it mentions, and the case comes back to IDLE
                caseService.addMessage(
                    caseId,
                    Actor(id = loopUser.id.toString(), displayName = "Loop User", role = ActorRole.USER),
                    listOf(MessageContent.Text("@$helperName and now?")),
                )
                withTimeout(8_000) {
                    while (events.findByParent(caseId).filterIsInstance<AgentFinishedEvent>().size < 2 ||
                        caseService.getById(caseId).status != CaseStatus.IDLE
                    ) {
                        delay(20)
                    }
                }
                events.findByParent(caseId).filterIsInstance<AgentFinishedEvent>().last().agentName shouldBe helperName
            } finally {
                caseService.shutdown()
            }
        }
    })
